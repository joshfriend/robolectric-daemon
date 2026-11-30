package com.fueledbycaffeine.robolectricdaemon

import java.io.File
import java.io.IOException
import java.net.JarURLConnection
import java.net.URL
import java.net.URLClassLoader
import java.security.CodeSigner
import java.security.CodeSource
import java.util.concurrent.ConcurrentHashMap
import java.util.jar.JarFile
import java.util.jar.Manifest
import java.util.zip.ZipFile

/**
 * The dependency loader. It also lists project directories so Robolectric (which copies its URLs)
 * can read project resources, but defers project classes to the current epoch.
 */
internal class BaseLoader(urls: Array<URL>) : URLClassLoader(urls, ProtocolLoader) {
  @Volatile var project: ProjectLoader? = null
  @Volatile var rewriter: ((ByteArray) -> ByteArray?)? = null
  private val routed = ConcurrentHashMap.newKeySet<String>()
  private val rewriting = ThreadLocal.withInitial { false }
  // Jars read for rewriting, owned by this loader rather than the JVM-wide JarURLConnection cache.
  private val jars = ConcurrentHashMap<URL, JarFile>()

  /** Where by-name lookups from this loader's classes should go; see ProjectClassLookup. */
  fun projectContext(): ClassLoader = project ?: this

  override fun findClass(name: String): Class<*> {
    val rewrite = rewriter
    // The rewriter's own classes (and ASM) load through here too.
    if (rewrite == null || rewriting.get()) return super.findClass(name)
    val path = name.replace('.', '/') + ".class"
    val resource = findResource(path) ?: throw ClassNotFoundException(name)
    val location: URL
    val manifest: Manifest?
    val bytes: ByteArray
    try {
      val jarUrl = (resource.openConnection() as? JarURLConnection)?.jarFileURL
      if (jarUrl != null) {
        // Opened at the runtime version, as URLClassLoader does, so multi-release jars match.
        val jar =
          jars.computeIfAbsent(jarUrl) {
            JarFile(File(it.toURI()), true, ZipFile.OPEN_READ, JarFile.runtimeVersion())
          }
        val entry = jar.getJarEntry(path) ?: return super.findClass(name)
        bytes = jar.getInputStream(entry).use { it.readBytes() }
        // A signed jar's classes must keep its signers, which rewritten bytes can't claim.
        // They are known once the entry has been read.
        if (entry.codeSigners != null) return super.findClass(name)
        location = jarUrl
        manifest = jar.manifest
      } else {
        bytes = resource.openStream().use { it.readBytes() }
        location = URL(resource.toString().removeSuffix(path))
        manifest = null
      }
    } catch (_: IOException) {
      // URLClassLoader reads it again and reports the failure.
      return super.findClass(name)
    }
    rewriting.set(true)
    val rewritten =
      try {
        rewrite(bytes)
      } finally {
        rewriting.set(false)
      } ?: return super.findClass(name)
    // Define it as URLClassLoader would: same package metadata and code source as its neighbors.
    val packageName = name.substringBeforeLast('.', "")
    if (packageName.isNotEmpty() && getDefinedPackage(packageName) == null) {
      if (manifest != null) {
        definePackage(packageName, manifest, location)
      } else {
        definePackage(packageName, null, null, null, null, null, null, null)
      }
    }
    return defineClass(
      name,
      rewritten,
      0,
      rewritten.size,
      CodeSource(location, null as Array<CodeSigner>?),
    )
  }

  override fun close() {
    // Later lookups (e.g. from Robolectric's shutdown hook) fail as URLClassLoader's do.
    rewriter = null
    try {
      super.close()
    } finally {
      jars.values.forEach { it.close() }
      jars.clear()
    }
  }

  override fun loadClass(name: String, resolve: Boolean): Class<*> {
    val current = project
    if (current != null && name in current.owned) {
      routed.add(name)
      return current.loadClass(name)
    }
    return super.loadClass(name, resolve)
  }

  /**
   * Project classes the JVM has bound to this loader by name (e.g. `Class.forName(name, init,
   * thisLoader)`): it records the initiating loader and never asks again, so later epochs would get
   * the old class. Direct `loadClass` calls aren't recorded.
   */
  fun boundByName(): List<String> = buildList {
    for (name in routed.toList()) {
      val loaded = findLoadedClass(name)
      if (loaded != null && loaded.classLoader !== this@BaseLoader) {
        add(name)
      } else {
        routed.remove(name)
      }
    }
  }
}

/** Shares the protocol artifact without exposing the application's other dependencies. */
internal object ProtocolLoader :
  URLClassLoader(
    arrayOf(
      checkNotNull(WorkerRuntime::class.java.protectionDomain.codeSource) {
          "Worker protocol has no code source"
        }
        .location
    ),
    ClassLoader.getPlatformClassLoader(),
  ) {
  override fun findClass(name: String): Class<*> {
    if (findResource(name.replace('.', '/') + ".class") == null) {
      throw ClassNotFoundException(name)
    }
    // Keep the same class identities on both sides of the worker/runtime boundary.
    return WorkerRuntime::class.java.classLoader.loadClass(name)
  }
}

/** One request's copy of the project classes, child-first. */
internal class ProjectLoader(
  urls: Array<URL>,
  val owned: Set<String>,
  parent: ClassLoader,
) : URLClassLoader(urls, parent) {
  override fun loadClass(name: String, resolve: Boolean): Class<*> {
    if (name !in owned) {
      return parent.loadClass(name)
    }
    return synchronized(getClassLoadingLock(name)) {
      val loaded = findLoadedClass(name) ?: findClass(name)
      if (resolve) {
        resolveClass(loaded)
      }
      loaded
    }
  }
}
