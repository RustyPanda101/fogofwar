import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * Replaces direct calls to application {@code public static} methods with calls
 * to a generated dispatcher. Each call site passes a numeric id; the dispatcher
 * switches on that id and forwards to the real method. Arguments and return
 * values are preserved because the dispatcher's signature mirrors the target's.
 */
public class FunctionIndirection {

    static void apply(List<ClassNode> classNodes, Set<String> appClasses, JarProcessor.Stats stats) {
        // Which methods may we route through a dispatcher? Only public static ones
        // belonging to the application, so the dispatcher can always reach them.
        Set<String> eligibleTargets = new HashSet<>();
        for (ClassNode node : classNodes) {
            for (MethodNode m : node.methods) {
                if ((m.access & Opcodes.ACC_STATIC) != 0 && (m.access & Opcodes.ACC_PUBLIC) != 0) {
                    eligibleTargets.add(node.name + "|" + m.name + "|" + m.desc);
                }
            }
        }

        for (ClassNode node : classNodes) {
            stats.callsIndirected += processClass(node, appClasses, eligibleTargets);
        }
    }

    private static int processClass(ClassNode node, Set<String> appClasses, Set<String> eligibleTargets) {
        // Group the call sites in this class by target descriptor; each descriptor
        // gets one dispatcher method.
        Map<String, Dispatcher> dispatchers = new LinkedHashMap<>();
        Random random = new Random(node.name.hashCode());
        Set<String> usedNames = new HashSet<>();
        for (MethodNode m : node.methods) usedNames.add(m.name);
        Set<Integer> usedIds = new HashSet<>();

        int count = 0;
        for (MethodNode method : new ArrayList<>(node.methods)) {
            if (method.instructions == null) continue;
            for (AbstractInsnNode insn : method.instructions.toArray()) {
                if (insn.getOpcode() != Opcodes.INVOKESTATIC) continue;
                MethodInsnNode call = (MethodInsnNode) insn;
                String key = call.owner + "|" + call.name + "|" + call.desc;
                if (!appClasses.contains(call.owner) || !eligibleTargets.contains(key)) continue;

                Dispatcher dispatcher = dispatchers.computeIfAbsent(call.desc,
                        d -> new Dispatcher(uniqueName(usedNames, random), d));
                int id = dispatcher.add(call, nextId(usedIds, random));

                // Arguments are already on the stack; push the id as the trailing
                // argument, then redirect the call to the dispatcher.
                method.instructions.insertBefore(insn, pushInt(id));
                call.owner = node.name;
                call.name = dispatcher.name;
                call.desc = withTrailingInt(call.desc);
                call.itf = false;
                count++;
            }
        }

        for (Dispatcher dispatcher : dispatchers.values()) {
            node.methods.add(dispatcher.build());
        }
        return count;
    }

    /** Collects the targets for one descriptor and emits a switch-based method. */
    private static class Dispatcher {
        final String name;
        final String descriptor;                 // the original target descriptor
        final List<int[]> ids = new ArrayList<>(); // parallel: id -> index into targets
        final List<MethodInsnNode> targets = new ArrayList<>();

        Dispatcher(String name, String descriptor) {
            this.name = name;
            this.descriptor = descriptor;
        }

        int add(MethodInsnNode call, int id) {
            int index = targets.size();
            targets.add(new MethodInsnNode(Opcodes.INVOKESTATIC, call.owner, call.name, call.desc, call.itf));
            ids.add(new int[]{id, index});
            return id;
        }

        MethodNode build() {
            String dispatcherDesc = withTrailingInt(descriptor);
            MethodNode m = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, name, dispatcherDesc, null, null);
            InsnList code = new InsnList();

            Type[] args = Type.getArgumentTypes(descriptor);
            Type ret = Type.getReturnType(descriptor);
            int idSlot = argumentSlots(args); // the id sits after all original arguments

            // sort ids ascending (lookupswitch requires sorted keys)
            ids.sort((a, b) -> Integer.compare(a[0], b[0]));
            int[] keys = new int[ids.size()];
            LabelNode[] caseLabels = new LabelNode[ids.size()];
            for (int i = 0; i < ids.size(); i++) {
                keys[i] = ids.get(i)[0];
                caseLabels[i] = new LabelNode();
            }
            LabelNode defaultLabel = new LabelNode();

            code.add(new org.objectweb.asm.tree.VarInsnNode(Opcodes.ILOAD, idSlot));
            code.add(new LookupSwitchInsnNode(defaultLabel, keys, caseLabels));

            for (int i = 0; i < ids.size(); i++) {
                int targetIndex = ids.get(i)[1];
                code.add(caseLabels[i]);
                loadArguments(code, args);
                code.add(targets.get(targetIndex));
                code.add(new InsnNode(returnOpcode(ret)));
            }

            // default: should never happen, so fail loudly.
            code.add(defaultLabel);
            code.add(new TypeInsnNode(Opcodes.NEW, "java/lang/IllegalStateException"));
            code.add(new InsnNode(Opcodes.DUP));
            code.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/IllegalStateException",
                    "<init>", "()V", false));
            code.add(new InsnNode(Opcodes.ATHROW));

            m.instructions = code;
            return m;
        }
    }

    private static void loadArguments(InsnList code, Type[] args) {
        int slot = 0;
        for (Type arg : args) {
            code.add(new org.objectweb.asm.tree.VarInsnNode(arg.getOpcode(Opcodes.ILOAD), slot));
            slot += arg.getSize();
        }
    }

    private static int argumentSlots(Type[] args) {
        int slot = 0;
        for (Type arg : args) slot += arg.getSize();
        return slot;
    }

    private static int returnOpcode(Type ret) {
        if (ret.getSort() == Type.VOID) return Opcodes.RETURN;
        return ret.getOpcode(Opcodes.IRETURN);
    }

    private static String withTrailingInt(String descriptor) {
        int close = descriptor.indexOf(')');
        return descriptor.substring(0, close) + "I" + descriptor.substring(close);
    }

    private static AbstractInsnNode pushInt(int value) {
        if (value >= -1 && value <= 5) return new InsnNode(Opcodes.ICONST_0 + value);
        if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) return new IntInsnNode(Opcodes.BIPUSH, value);
        if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) return new IntInsnNode(Opcodes.SIPUSH, value);
        return new LdcInsnNode(value);
    }

    private static int nextId(Set<Integer> used, Random random) {
        int id;
        do {
            id = 10000 + random.nextInt(89999); // random-looking 5-digit id
        } while (!used.add(id));
        return id;
    }

    private static String uniqueName(Set<String> used, Random random) {
        String hex = "0123456789abcdef";
        while (true) {
            StringBuilder sb = new StringBuilder("d");
            for (int i = 0; i < 5; i++) sb.append(hex.charAt(random.nextInt(hex.length())));
            String name = sb.toString();
            if (used.add(name)) return name;
        }
    }
}
