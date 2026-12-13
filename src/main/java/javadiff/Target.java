package javadiff;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import javax.lang.model.SourceVersion;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.objectweb.asm.Opcodes.*;

record Target(Path classes, String signature, String javaCall, MethodNode code) {
    static Target load(Path classes, String selector, int arity) throws IOException, ClassNotFoundException {
        String[] parts = selector.split("#", -1);
        if (parts.length != 2 || !SourceVersion.isName(parts[0]) ||
                !SourceVersion.isIdentifier(parts[1]) || SourceVersion.isKeyword(parts[1])) {
            throw new IllegalArgumentException("expected package.Class#method, got " + selector);
        }
        Path file = classes.resolve(parts[0].replace('.', '/') + ".class");
        if (!Files.isRegularFile(file)) throw new IllegalArgumentException("class file not found: " + file);

        // Resolve public enclosing classes and the Java source name without initialization.
        String javaCall;
        try (var loader = new URLClassLoader(new URL[]{classes.toUri().toURL()},
                ClassLoader.getPlatformClassLoader())) {
            Class<?> type = Class.forName(parts[0], false, loader);
            if (type.getClassLoader() != loader || type.getCanonicalName() == null) {
                throw new IllegalArgumentException("expected a named class in --classes: " + parts[0]);
            }
            for (Class<?> c = type; c != null; c = c.getEnclosingClass()) {
                if (!Modifier.isPublic(c.getModifiers())) {
                    throw new IllegalArgumentException("class must be public: " + c.getName());
                }
            }
            javaCall = type.getCanonicalName() + "." + parts[1];
        }

        ClassNode node = read(file);
        String descriptor = "(" + "I".repeat(arity) + ")I";
        String signature = selector + descriptor;
        boolean found = false;
        for (MethodNode method : node.methods) {
            if (!method.name.equals(parts[1])) continue;
            found = true;
            if (!method.desc.equals(descriptor)) continue;
            if ((method.access & (ACC_PUBLIC | ACC_STATIC)) != (ACC_PUBLIC | ACC_STATIC)) break;
            return new Target(classes, signature, javaCall, method);
        }
        throw new IllegalArgumentException(found ? "expected public static int method " + signature
                : "method not found: " + selector);
    }

    Target helper(MethodInsnNode call) {
        String owner = call.owner.replace('/', '.');
        String name = owner + "#" + call.name + call.desc;
        String resource = call.owner + ".class";
        if (SourceVersion.isName(owner) && call.desc.matches("\\(I*\\)I")
                && ClassLoader.getPlatformClassLoader().getResource(resource) == null) {
            try {
                ClassNode node = read(classes.resolve(resource));
                for (MethodNode method : node.methods) {
                    if (node.name.equals(call.owner) && method.name.equals(call.name)
                            && method.desc.equals(call.desc) && (method.access & ACC_STATIC) != 0) {
                        return new Target(classes, name, owner + "." + method.name, method);
                    }
                }
            } catch (IOException e) {
                throw new Incomplete("cannot read static callee " + name + ": " + e);
            }
        }
        throw new Incomplete("unsupported static call " + name);
    }

    private static ClassNode read(Path file) throws IOException {
        var node = new ClassNode();
        new ClassReader(Files.readAllBytes(file)).accept(node, ClassReader.SKIP_FRAMES);
        return node;
    }
}
