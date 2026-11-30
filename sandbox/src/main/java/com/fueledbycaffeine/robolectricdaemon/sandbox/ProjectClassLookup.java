package com.fueledbycaffeine.robolectricdaemon.sandbox;

import com.fueledbycaffeine.robolectricdaemon.DaemonContract;

/**
 * Replacement for {@link Class#forName} calls in library classes defined by the persistent
 * sandbox loader. A by-name lookup through the sandbox loader makes the JVM record the sandbox as
 * an initiating loader of the returned project class, which can't be undone and forces a fresh
 * sandbox on the next run. Routing the lookup through the current project loader records it
 * there instead, and that loader is discarded with the run.
 *
 * <p>Shared from the parent loader (like {@link ProjectContext}) so the sandbox never defines, and
 * rewrites, its own copy.
 */
public final class ProjectClassLookup {
  /**
   * Opt-in, set on the worker JVM by {@code -Probolectric.daemon.rewriteClassForName=true}. Kept
   * here rather than in {@link ForNameRewriter} so that checking it never loads ASM.
   */
  static final boolean ENABLED =
      Boolean.getBoolean(DaemonContract.REWRITE_CLASS_FOR_NAME_PROPERTY);

  private ProjectClassLookup() {}

  /** Replaces {@code Class.forName(name)} in {@code caller}. */
  public static Class<?> forName(String name, Class<?> caller) throws ClassNotFoundException {
    return forName(name, true, caller.getClassLoader());
  }

  /** Replaces {@code Class.forName(name, initialize, loader)}. */
  public static Class<?> forName(String name, boolean initialize, ClassLoader loader)
      throws ClassNotFoundException {
    if (loader instanceof ProjectContext) {
      loader = ((ProjectContext) loader).projectContext();
    } else if (loader != null) {
      // The worker's dependency loader, which can't see ProjectContext's class.
      try {
        loader = (ClassLoader) loader.getClass().getMethod("projectContext").invoke(loader);
      } catch (ReflectiveOperationException ignored) {
        // Not a daemon loader.
      }
    }
    return Class.forName(name, initialize, loader);
  }
}
