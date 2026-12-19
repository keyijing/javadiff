package javadiff;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import javax.lang.model.SourceVersion;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

import static org.objectweb.asm.Opcodes.*;

record Target(String classpath, String signature, String javaCall,
              ValueType.Signature types, MethodNode code) {

    static List<Path> parseClasspath(String spec) {
        String[] entries = spec.split(java.util.regex.Pattern.quote(File.pathSeparator));
        var list = new ArrayList<Path>(entries.length);
        for (String entry : entries) {
            if (entry.isBlank()) continue;
            Path p = Path.of(entry.trim());
            boolean ok = Files.isDirectory(p) || (Files.isRegularFile(p) && p.toString().endsWith(".jar"));
            if (!ok) throw new IllegalArgumentException("--classes entry is not a directory or .jar: " + p);
            list.add(p);
        }
        if (list.isEmpty()) throw new IllegalArgumentException("--classes is empty");
        return List.copyOf(list);
    }

    static URL[] toUrls(List<Path> paths) throws IOException {
        var urls = new URL[paths.size()];
        for (int i = 0; i < paths.size(); i++) urls[i] = paths.get(i).toUri().toURL();
        return urls;
    }

    static boolean sameClasspath(List<Path> a, List<Path> b) throws IOException {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!Files.isSameFile(a.get(i), b.get(i))) return false;
        }
        return true;
    }

    static Target load(String classpath, String selector, String explicitSig, int arity)
            throws IOException, ClassNotFoundException {
        int hash = selector.indexOf('#');
        if (hash < 0 || selector.indexOf('#', hash + 1) >= 0) {
            throw new IllegalArgumentException("expected package.Class#method, got " + selector);
        }
        String className = selector.substring(0, hash);
        String member = selector.substring(hash + 1);
        String inlineSig = null;
        int paren = member.indexOf('(');
        if (paren >= 0) {
            inlineSig = member.substring(paren);
            member = member.substring(0, paren);
        }
        if (!SourceVersion.isName(className) || !SourceVersion.isIdentifier(member)
                || SourceVersion.isKeyword(member)) {
            throw new IllegalArgumentException("expected package.Class#method, got " + selector);
        }
        if (inlineSig != null && explicitSig != null) {
            throw new IllegalArgumentException("specify signature either inline or via --sig, not both");
        }
        String sigSpec = inlineSig != null ? inlineSig : explicitSig;
        if (sigSpec != null && arity >= 0) {
            throw new IllegalArgumentException("use either --sig or --arity, not both");
        }

        List<Path> entries = parseClasspath(classpath);
        String resource = className.replace('.', '/') + ".class";
        byte[] bytes = readClassBytes(entries, resource);
        if (bytes == null) throw new IllegalArgumentException("class file not found: " + resource);

        // Resolve public enclosing classes and the Java source name without initialization.
        String javaCall;
        try (var loader = new URLClassLoader(toUrls(entries), ClassLoader.getPlatformClassLoader())) {
            Class<?> type = Class.forName(className, false, loader);
            if (type.getClassLoader() != loader || type.getCanonicalName() == null) {
                throw new IllegalArgumentException("expected a named class in --classes: " + className);
            }
            for (Class<?> c = type; c != null; c = c.getEnclosingClass()) {
                if (!Modifier.isPublic(c.getModifiers())) {
                    throw new IllegalArgumentException("class must be public: " + c.getName());
                }
            }
            javaCall = type.getCanonicalName() + "." + member;
        }

        ClassNode node = parseClass(bytes);
        ValueType.Signature wanted = sigSpec != null ? ValueType.parseUserSignature(sigSpec)
                : (arity >= 0 ? ValueType.intSignature(arity) : null);

        boolean nameFound = false;
        var matches = new ArrayList<MethodNode>();
        var allPublicStatic = new ArrayList<String>();
        for (MethodNode method : node.methods) {
            if (!method.name.equals(member)) continue;
            nameFound = true;
            if ((method.access & (ACC_PUBLIC | ACC_STATIC)) != (ACC_PUBLIC | ACC_STATIC)) continue;
            allPublicStatic.add(method.desc);
            ValueType.Signature actual = ValueType.parseDescriptor(method.desc, false);
            if (actual == null) continue;
            if (wanted == null) {
                matches.add(method);
            } else if (wanted.ret() == null) {
                if (actual.params().equals(wanted.params())) matches.add(method);
            } else if (method.desc.equals(wanted.descriptor())) {
                matches.add(method);
            }
        }
        if (matches.size() == 1) {
            MethodNode chosen = matches.get(0);
            ValueType.Signature actual = ValueType.parseDescriptor(chosen.desc, false);
            String canonicalSel = className + "#" + member + chosen.desc;
            return new Target(classpath, canonicalSel, javaCall, actual, chosen);
        }
        if (matches.size() > 1) {
            String list = matches.stream().map(m -> m.desc).collect(Collectors.joining(", "));
            throw new IllegalArgumentException("overloaded method " + className + "#" + member
                    + " (" + list + "); specify --sig or --arity");
        }
        if (!nameFound) throw new IllegalArgumentException("method not found: " + selector);
        String expected = wanted != null ? wanted.descriptor() : "supported public static method";
        throw new IllegalArgumentException("expected public static method " + className + "#" + member
                + expected + (allPublicStatic.isEmpty() ? "" : "; found " + allPublicStatic));
    }

    Target helper(MethodInsnNode call) {
        String owner = call.owner.replace('/', '.');
        String name = owner + "#" + call.name + call.desc;
        String resource = call.owner + ".class";
        ValueType.Signature sig = ValueType.parseDescriptor(call.desc, true);
        if (sig != null && SourceVersion.isName(owner)
                && ClassLoader.getPlatformClassLoader().getResource(resource) == null) {
            try {
                byte[] bytes = readClassBytes(parseClasspath(classpath), resource);
                if (bytes != null) {
                    ClassNode node = parseClass(bytes);
                    for (MethodNode method : node.methods) {
                        if (node.name.equals(call.owner) && method.name.equals(call.name)
                                && method.desc.equals(call.desc) && (method.access & ACC_STATIC) != 0) {
                            return new Target(classpath, name, owner + "." + method.name, sig, method);
                        }
                    }
                }
            } catch (IOException e) {
                throw new Incomplete("cannot read static callee " + name + ": " + e);
            }
        }
        throw new Incomplete("unsupported static call " + name);
    }

    private static byte[] readClassBytes(List<Path> entries, String resource) throws IOException {
        for (Path entry : entries) {
            if (Files.isDirectory(entry)) {
                Path file = entry.resolve(resource);
                if (Files.isRegularFile(file)) return Files.readAllBytes(file);
            } else {
                try (var jar = new JarFile(entry.toFile())) {
                    JarEntry je = jar.getJarEntry(resource);
                    if (je != null) {
                        try (var in = jar.getInputStream(je)) { return in.readAllBytes(); }
                    }
                }
            }
        }
        return null;
    }

    private static ClassNode parseClass(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_FRAMES);
        return node;
    }
}
