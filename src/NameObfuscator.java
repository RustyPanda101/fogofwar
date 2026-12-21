import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.MethodNode;

import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Renames application classes, methods and fields to generated identifiers while
 * keeping every internal reference consistent. Members that the JVM or a library
 * dictates (constructors, main, anything overriding a library method, bridges,
 * synthetic members) are left alone so behaviour is preserved.
 */
public class NameObfuscator {

    static Map<String, String> apply(List<ClassNode> classNodes, Set<String> appClasses, JarProcessor.Stats stats) {
        NameGenerator gen = new NameGenerator();
        Map<String, ClassNode> byName = new HashMap<>();
        for (ClassNode node : classNodes) byName.put(node.name, node);

        // --- classes: every application class gets a new flat name ---
        Map<String, String> classMap = new HashMap<>();
        for (ClassNode node : classNodes) {
            classMap.put(node.name, gen.next());
        }

        // --- methods: grouped by (name + descriptor) so overrides stay in sync ---
        // A group is renamable only if none of the classes declaring it inherits a
        // method of the same shape from a library (which would make this an override).
        Map<String, List<String>> methodOwners = new HashMap<>(); // name|desc -> declaring classes
        for (ClassNode node : classNodes) {
            for (MethodNode m : node.methods) {
                if (!renamableMethod(m)) continue;
                methodOwners.computeIfAbsent(m.name + "|" + m.desc, k -> new ArrayList<>()).add(node.name);
            }
        }

        Map<String, String> methodMap = new HashMap<>(); // owner|name|desc -> newName
        for (Map.Entry<String, List<String>> group : methodOwners.entrySet()) {
            String nameDesc = group.getKey();
            int bar = nameDesc.indexOf('|');
            String mName = nameDesc.substring(0, bar);
            String mDesc = nameDesc.substring(bar + 1);

            boolean renamable = true;
            for (String owner : group.getValue()) {
                if (overridesLibraryMethod(byName.get(owner), byName, appClasses, mName, mDesc)) {
                    renamable = false;
                    break;
                }
            }
            if (!renamable) continue;

            String newName = gen.next();
            for (String owner : group.getValue()) {
                methodMap.put(owner + "|" + mName + "|" + mDesc, newName);
            }
        }

        // --- fields: one new name per declared field; inherited references are
        // resolved by walking the hierarchy at lookup time ---
        Map<String, String> fieldMap = new HashMap<>(); // owner|name|desc -> newName
        for (ClassNode node : classNodes) {
            for (FieldNode f : node.fields) {
                if (!renamableField(f)) continue;
                fieldMap.put(node.name + "|" + f.name + "|" + f.desc, gen.next());
            }
        }

        Remapper remapper = new ResolvingRemapper(classMap, methodMap, fieldMap, byName, appClasses);

        // Rebuild every class through the remapper and drop debug metadata.
        List<ClassNode> rebuilt = new ArrayList<>();
        for (ClassNode node : classNodes) {
            ClassNode copy = new ClassNode();
            node.accept(new ClassRemapper(copy, remapper));
            stripDebug(copy);
            rebuilt.add(copy);
        }
        classNodes.clear();
        classNodes.addAll(rebuilt);

        appClasses.clear();
        for (ClassNode node : classNodes) appClasses.add(node.name);

        stats.namesChanged = classMap.size() + countDistinct(methodMap) + fieldMap.size();
        return classMap;
    }

    private static boolean renamableMethod(MethodNode m) {
        if (m.name.equals("<init>") || m.name.equals("<clinit>")) return false;
        if (m.name.equals("main") && m.desc.equals("([Ljava/lang/String;)V")
                && (m.access & Opcodes.ACC_STATIC) != 0) return false; // entry point
        if ((m.access & (Opcodes.ACC_SYNTHETIC | Opcodes.ACC_BRIDGE)) != 0) return false;
        return true;
    }

    private static boolean renamableField(FieldNode f) {
        if ((f.access & Opcodes.ACC_SYNTHETIC) != 0) return false;
        if (f.name.equals("serialVersionUID")) return false;
        return true;
    }

    /** True if this method shape is declared by any library type above the class. */
    private static boolean overridesLibraryMethod(ClassNode node, Map<String, ClassNode> byName,
                                                  Set<String> appClasses, String name, String desc) {
        Deque<String> work = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        addSupers(node, work);
        while (!work.isEmpty()) {
            String type = work.poll();
            if (type == null || !seen.add(type)) continue;
            if (appClasses.contains(type)) {
                addSupers(byName.get(type), work);
            } else if (libraryDeclaresMethod(type, name, desc)) {
                return true;
            }
        }
        return false;
    }

    private static void addSupers(ClassNode node, Deque<String> work) {
        if (node == null) return;
        if (node.superName != null) work.add(node.superName);
        if (node.interfaces != null) work.addAll(node.interfaces);
    }

    private static final Map<String, Boolean> LIBRARY_METHOD_CACHE = new HashMap<>();

    /** Reflectively check whether a library class (and its ancestors) declares name+desc. */
    private static boolean libraryDeclaresMethod(String internalName, String name, String desc) {
        String key = internalName + "|" + name + "|" + desc;
        Boolean cached = LIBRARY_METHOD_CACHE.get(key);
        if (cached != null) return cached;

        boolean result;
        try {
            Class<?> clazz = Class.forName(internalName.replace('/', '.'), false,
                    NameObfuscator.class.getClassLoader());
            result = hasMethod(clazz, name, desc);
        } catch (Throwable t) {
            result = true; // can't inspect it, so assume it might be an override we must keep
        }
        LIBRARY_METHOD_CACHE.put(key, result);
        return result;
    }

    private static boolean hasMethod(Class<?> clazz, String name, String desc) {
        for (Class<?> c = clazz; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && Type.getMethodDescriptor(m).equals(desc)) return true;
            }
            for (Class<?> iface : c.getInterfaces()) {
                if (hasMethod(iface, name, desc)) return true;
            }
        }
        return false;
    }

    private static void stripDebug(ClassNode node) {
        node.sourceFile = null;
        node.sourceDebug = null;
        for (MethodNode m : node.methods) {
            m.localVariables = null;
            if (m.instructions == null) continue;
            for (AbstractInsnNode insn : m.instructions.toArray()) {
                if (insn instanceof LineNumberNode) {
                    m.instructions.remove(insn);
                }
            }
        }
    }

    private static int countDistinct(Map<String, String> map) {
        return new HashSet<>(map.values()).size();
    }

    /** Resolves method/field references by walking the application class hierarchy. */
    private static class ResolvingRemapper extends Remapper {
        private final Map<String, String> classMap;
        private final Map<String, String> methodMap;
        private final Map<String, String> fieldMap;
        private final Map<String, ClassNode> byName;
        private final Set<String> appClasses;

        ResolvingRemapper(Map<String, String> classMap, Map<String, String> methodMap,
                          Map<String, String> fieldMap, Map<String, ClassNode> byName, Set<String> appClasses) {
            this.classMap = classMap;
            this.methodMap = methodMap;
            this.fieldMap = fieldMap;
            this.byName = byName;
            this.appClasses = appClasses;
        }

        @Override
        public String map(String internalName) {
            return classMap.getOrDefault(internalName, internalName);
        }

        @Override
        public String mapMethodName(String owner, String name, String descriptor) {
            String mapped = resolve(methodMap, owner, name, descriptor);
            return mapped != null ? mapped : name;
        }

        @Override
        public String mapFieldName(String owner, String name, String descriptor) {
            String mapped = resolve(fieldMap, owner, name, descriptor);
            return mapped != null ? mapped : name;
        }

        /** Look up owner|name|desc, then walk up the super/interface chain of app classes. */
        private String resolve(Map<String, String> map, String owner, String name, String desc) {
            if (!appClasses.contains(owner)) return null;
            Deque<String> work = new ArrayDeque<>();
            Set<String> seen = new HashSet<>();
            work.add(owner);
            while (!work.isEmpty()) {
                String type = work.poll();
                if (type == null || !seen.add(type)) continue;
                if (!appClasses.contains(type)) continue;
                String hit = map.get(type + "|" + name + "|" + desc);
                if (hit != null) return hit;
                addSupers(byName.get(type), work);
            }
            return null;
        }
    }

    /** Generates unique, random-looking identifiers from a fixed seed (reproducible per run). */
    private static class NameGenerator {
        private final Random random = new Random(0xF06L);
        private final Set<String> used = new HashSet<>();
        private static final String HEX = "0123456789abcdef";
        private static final String LETTERS = "abcdefghijklmnopqrstuvwxyz";

        String next() {
            while (true) {
                StringBuilder sb = new StringBuilder();
                sb.append(LETTERS.charAt(random.nextInt(LETTERS.length())));
                for (int i = 0; i < 5; i++) sb.append(HEX.charAt(random.nextInt(HEX.length())));
                String candidate = sb.toString();
                if (used.add(candidate)) return candidate;
            }
        }
    }
}
