import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TypeInsnNode;

import java.util.List;
import java.util.Random;

/**
 * Adds an opaque predicate to the start of each eligible method. The predicate
 * {@code (r | 1) != 0} is always true, so the real body always runs, but a
 * decompiler sees an extra branch guarding a dead "throw" path. Constructors and
 * static initializers are skipped to avoid the stricter rules around them.
 */
public class ControlFlowObfuscator {

    static void apply(List<ClassNode> classNodes, JarProcessor.Stats stats) {
        for (ClassNode node : classNodes) {
            Random random = new Random(node.name.hashCode() * 31L + 7);
            for (MethodNode method : node.methods) {
                if (!eligible(method)) continue;
                addOpaquePredicate(method, random);
                stats.methodsBranched++;
            }
        }
    }

    private static boolean eligible(MethodNode method) {
        if (method.name.equals("<init>") || method.name.equals("<clinit>")) return false;
        if ((method.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) return false;
        return method.instructions != null && method.instructions.size() > 0;
    }

    private static void addOpaquePredicate(MethodNode method, Random random) {
        LabelNode realStart = new LabelNode();
        InsnList prefix = new InsnList();

        // (r | 1) is always odd, so always non-zero -> IFNE is always taken.
        prefix.add(new LdcInsnNode(random.nextInt()));
        prefix.add(new InsnNode(Opcodes.ICONST_1));
        prefix.add(new InsnNode(Opcodes.IOR));
        prefix.add(new JumpInsnNode(Opcodes.IFNE, realStart));

        // Dead branch: never executed, but it looks like a real alternative.
        prefix.add(new TypeInsnNode(Opcodes.NEW, "java/lang/RuntimeException"));
        prefix.add(new InsnNode(Opcodes.DUP));
        prefix.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, "java/lang/RuntimeException",
                "<init>", "()V", false));
        prefix.add(new InsnNode(Opcodes.ATHROW));

        prefix.add(realStart);
        method.instructions.insert(prefix);
    }
}
