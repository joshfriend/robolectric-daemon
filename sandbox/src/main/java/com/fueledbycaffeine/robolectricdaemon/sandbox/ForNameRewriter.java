package com.fueledbycaffeine.robolectricdaemon.sandbox;

import java.nio.charset.StandardCharsets;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/** Rewrites {@link Class#forName} call sites to {@link ProjectClassLookup}. */
final class ForNameRewriter {
  private static final String CLASS = "java/lang/Class";
  private static final String LOOKUP = Type.getInternalName(ProjectClassLookup.class);
  private static final String FOR_NAME_1 = "(Ljava/lang/String;)Ljava/lang/Class;";
  private static final String FOR_NAME_3 = "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;";
  private static final byte[] MARKER = "forName".getBytes(StandardCharsets.US_ASCII);

  private ForNameRewriter() {}

  /**
   * Returns the rewritten class, or null when it has no {@code Class.forName} call or ASM can't
   * read its class-file version. An unchanged class keeps the daemon's bound-by-name detection.
   */
  static byte[] rewrite(byte[] bytes) {
    if (!contains(bytes, MARKER)) {
      return null;
    }
    ClassReader reader;
    try {
      reader = new ClassReader(bytes);
    } catch (IllegalArgumentException e) {
      // ASM rejects newer class-file versions.
      return null;
    }
    if (reader.getClassName().startsWith("com/fueledbycaffeine/robolectricdaemon/")) {
      return null;
    }
    ClassWriter writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
    boolean[] changed = {false};
    reader.accept(
        new ClassVisitor(Opcodes.ASM9, writer) {
          private String owner;
          private int version;

          @Override
          public void visit(
              int version, int access, String name, String signature, String superName,
              String[] interfaces) {
            this.owner = name;
            this.version = version & 0xFFFF;
            super.visit(version, access, name, signature, superName, interfaces);
          }

          @Override
          public MethodVisitor visitMethod(
              int access, String name, String descriptor, String signature, String[] exceptions) {
            MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);
            return new MethodVisitor(Opcodes.ASM9, next) {
              @Override
              public void visitMethodInsn(
                  int opcode, String insnOwner, String insnName, String insnDescriptor,
                  boolean isInterface) {
                if (opcode == Opcodes.INVOKESTATIC
                    && insnOwner.equals(CLASS)
                    && insnName.equals("forName")) {
                  // ldc of a class constant needs class-file version 49 (Java 5).
                  if (insnDescriptor.equals(FOR_NAME_1) && version >= Opcodes.V1_5) {
                    super.visitLdcInsn(Type.getObjectType(owner));
                    super.visitMethodInsn(
                        Opcodes.INVOKESTATIC, LOOKUP, "forName",
                        "(Ljava/lang/String;Ljava/lang/Class;)Ljava/lang/Class;", false);
                    changed[0] = true;
                    return;
                  }
                  if (insnDescriptor.equals(FOR_NAME_3)) {
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, LOOKUP, "forName", FOR_NAME_3, false);
                    changed[0] = true;
                    return;
                  }
                }
                super.visitMethodInsn(opcode, insnOwner, insnName, insnDescriptor, isInterface);
              }
            };
          }
        },
        0);
    return changed[0] ? writer.toByteArray() : null;
  }

  private static boolean contains(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i <= haystack.length - needle.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return true;
    }
    return false;
  }
}
