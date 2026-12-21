import java.io.File;

/**
 * Command-line entry point. Parses the input/output paths and the flags that
 * decide which transformations run, then hands everything to JarProcessor.
 */
public class Main {

    public static void main(String[] args) {
        if (args.length < 2) {
            printUsage();
            System.exit(1);
        }

        String inputPath = args[0];
        String outputPath = args[1];

        boolean names = false;
        boolean indirection = false;
        boolean controlFlow = false;

        for (int i = 2; i < args.length; i++) {
            switch (args[i]) {
                case "--names":        names = true; break;
                case "--indirection":  indirection = true; break;
                case "--control-flow": controlFlow = true; break;
                case "--all":          names = indirection = controlFlow = true; break;
                default:
                    System.err.println("Unknown option: " + args[i]);
                    printUsage();
                    System.exit(1);
            }
        }

        // No flags means apply everything.
        if (!names && !indirection && !controlFlow) {
            names = indirection = controlFlow = true;
        }

        File input = new File(inputPath);
        if (!input.isFile()) {
            System.err.println("Input JAR not found: " + inputPath);
            System.exit(1);
        }

        try {
            JarProcessor processor = new JarProcessor(names, indirection, controlFlow);
            processor.process(input, new File(outputPath));
        } catch (Exception e) {
            System.err.println("Failed: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static void printUsage() {
        System.out.println("Fog of War - a small Java bytecode obfuscator");
        System.out.println();
        System.out.println("Usage:");
        System.out.println("  java -cp \".:lib/asm.jar\" Main <input.jar> <output.jar> [options]");
        System.out.println();
        System.out.println("Options:");
        System.out.println("  --names          rename classes, methods and fields");
        System.out.println("  --indirection    route static calls through a dispatcher");
        System.out.println("  --control-flow   add opaque predicates to method bodies");
        System.out.println("  --all            apply all three (this is the default)");
        System.out.println();
        System.out.println("With no options, all three transformations are applied.");
    }
}
