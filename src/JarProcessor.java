import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.util.CheckClassAdapter;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

/**
 * Reads a JAR into memory, runs the enabled transformations over every class,
 * then writes a new JAR. Non-class resources are copied through untouched.
 */
public class JarProcessor {

    private final boolean names;
    private final boolean indirection;
    private final boolean controlFlow;

    JarProcessor(boolean names, boolean indirection, boolean controlFlow) {
        this.names = names;
        this.indirection = indirection;
        this.controlFlow = controlFlow;
    }

    /** Running totals shown in the final console summary. */
    static class Stats {
        int classes;
        int namesChanged;
        int callsIndirected;
        int methodsBranched;
        int verifyErrors;
    }

    void process(File inputFile, File outputFile) throws Exception {
        List<ClassNode> classNodes = new ArrayList<>();
        Map<String, byte[]> resources = new HashMap<>();
        Manifest manifest;

        try (JarFile jar = new JarFile(inputFile)) {
            manifest = jar.getManifest();
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (name.equals("META-INF/MANIFEST.MF")) continue;
                if (isSignatureFile(name)) continue; // renaming invalidates signatures

                byte[] bytes = jar.getInputStream(entry).readAllBytes();
                if (name.endsWith(".class")) {
                    ClassNode node = new ClassNode();
                    new ClassReader(bytes).accept(node, 0);
                    classNodes.add(node);
                } else {
                    resources.put(name, bytes);
                }
            }
        }

        Set<String> appClasses = new HashSet<>();
        for (ClassNode node : classNodes) appClasses.add(node.name);

        Stats stats = new Stats();
        stats.classes = classNodes.size();

        // Transformations run in order; each one works on the result of the last.
        Map<String, String> classRenames = new HashMap<>();
        if (names) {
            classRenames = NameObfuscator.apply(classNodes, appClasses, stats);
        }
        if (indirection) {
            FunctionIndirection.apply(classNodes, appClasses, stats);
        }
        if (controlFlow) {
            ControlFlowObfuscator.apply(classNodes, stats);
        }

        writeJar(outputFile, classNodes, resources, manifest, classRenames, stats);
        printSummary(outputFile, stats);
    }

    private void writeJar(File outputFile, List<ClassNode> classNodes, Map<String, byte[]> resources,
                          Manifest manifest, Map<String, String> classRenames, Stats stats) throws Exception {

        // The writer needs the (possibly renamed) class hierarchy to compute stack
        // map frames for classes that are not on the JVM's own classpath.
        Map<String, String> superNames = new HashMap<>();
        Set<String> appNames = new HashSet<>();
        for (ClassNode node : classNodes) {
            superNames.put(node.name, node.superName);
            appNames.add(node.name);
        }

        Manifest outManifest = cleanManifest(manifest, classRenames);

        try (JarOutputStream out = outManifest != null
                ? new JarOutputStream(new FileOutputStream(outputFile), outManifest)
                : new JarOutputStream(new FileOutputStream(outputFile))) {

            for (ClassNode node : classNodes) {
                ClassWriter writer = new HierarchyClassWriter(ClassWriter.COMPUTE_FRAMES, superNames, appNames);
                node.accept(writer);
                byte[] bytes = writer.toByteArray();
                stats.verifyErrors += verify(bytes);
                out.putNextEntry(new JarEntry(node.name + ".class"));
                out.write(bytes);
                out.closeEntry();
            }

            for (Map.Entry<String, byte[]> res : resources.entrySet()) {
                out.putNextEntry(new JarEntry(res.getKey()));
                out.write(res.getValue());
                out.closeEntry();
            }
        }
    }

    /** Rebuild the manifest keeping only main attributes, and repoint Main-Class if it was renamed. */
    private Manifest cleanManifest(Manifest original, Map<String, String> classRenames) {
        if (original == null) return null;
        Manifest clean = new Manifest();
        Attributes main = clean.getMainAttributes();
        main.putAll(original.getMainAttributes());

        String mainClass = main.getValue(Attributes.Name.MAIN_CLASS);
        if (mainClass != null) {
            String internal = mainClass.replace('.', '/');
            String renamed = classRenames.get(internal);
            if (renamed != null) {
                main.put(Attributes.Name.MAIN_CLASS, renamed.replace('/', '.'));
            }
        }
        return clean;
    }

    /**
     * Runs ASM's structural checker and returns 1 if the class is malformed.
     * Data-flow verification is deliberately off: it would try to load our
     * renamed classes by name, which fails simply because they are not on the
     * classpath. The JVM verifies the real bytecode again when the JAR is run.
     */
    private int verify(byte[] bytes) {
        try {
            new ClassReader(bytes).accept(new CheckClassAdapter(new ClassWriter(0), false), 0);
            return 0;
        } catch (Exception e) {
            System.err.println("Verification problem: " + e.getMessage());
            return 1;
        }
    }

    private boolean isSignatureFile(String name) {
        String upper = name.toUpperCase();
        return upper.startsWith("META-INF/") &&
                (upper.endsWith(".SF") || upper.endsWith(".RSA") || upper.endsWith(".DSA") || upper.endsWith(".EC"));
    }

    private void printSummary(File outputFile, Stats stats) {
        System.out.println("Classes processed:  " + stats.classes);
        if (names)       System.out.println("Names changed:      " + stats.namesChanged);
        if (indirection) System.out.println("Calls indirected:   " + stats.callsIndirected);
        if (controlFlow) System.out.println("Methods branched:   " + stats.methodsBranched);
        if (stats.verifyErrors > 0) {
            System.out.println("Verification errors: " + stats.verifyErrors);
        }
        System.out.println("Output written to:  " + outputFile.getPath());
    }

    /**
     * A ClassWriter that knows the application's class hierarchy. COMPUTE_FRAMES
     * normally loads classes to find a common superclass; our classes are not on
     * the classpath, so we answer from the nodes we hold and fall back to Object.
     */
    private static class HierarchyClassWriter extends ClassWriter {
        private final Map<String, String> superNames;
        private final Set<String> appNames;

        HierarchyClassWriter(int flags, Map<String, String> superNames, Set<String> appNames) {
            super(flags);
            this.superNames = superNames;
            this.appNames = appNames;
        }

        @Override
        protected String getCommonSuperClass(String type1, String type2) {
            try {
                if (!appNames.contains(type1) && !appNames.contains(type2)) {
                    return super.getCommonSuperClass(type1, type2);
                }
                List<String> chain1 = ancestors(type1);
                for (String candidate : chain1) {
                    if (ancestors(type2).contains(candidate)) return candidate;
                }
            } catch (Throwable ignored) {
                // fall through
            }
            return "java/lang/Object";
        }

        /** Walk the superclass chain up to Object, using our nodes for app classes. */
        private List<String> ancestors(String type) {
            List<String> result = new ArrayList<>();
            String current = type;
            while (current != null && !current.equals("java/lang/Object")) {
                result.add(current);
                if (appNames.contains(current)) {
                    current = superNames.get(current);
                } else {
                    try {
                        Class<?> loaded = Class.forName(current.replace('/', '.'), false,
                                getClass().getClassLoader());
                        Class<?> sup = loaded.getSuperclass();
                        current = sup == null ? null : sup.getName().replace('.', '/');
                    } catch (Throwable t) {
                        current = null;
                    }
                }
            }
            result.add("java/lang/Object");
            return result;
        }
    }
}
