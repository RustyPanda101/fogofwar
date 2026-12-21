# Fog of War

A small command-line tool that takes a compiled `.jar` and spits out an obfuscated
one. It's a weekend-sized project I built to get my hands dirty with JVM bytecode
and [ASM](https://asm.ow2.io/). It does three things: renames identifiers, hides
static calls behind a dispatcher, and sprinkles in some fake branches.

It's meant for small apps you compiled yourself. It is not a production obfuscator
and makes no security promises — it's a learning project.

## Requirements

- JDK 17 or newer (built and tested on JDK 21)
- ASM, which is already bundled in `lib/asm.jar`

## Building and running

```
javac -cp lib/asm.jar -d out src/*.java
java -cp "out:lib/asm.jar" Main input.jar output.jar
```

On Windows use `;` instead of `:` in the classpath.

By default all three transformations run. You can also pick individual ones:

```
java -cp "out:lib/asm.jar" Main input.jar output.jar --names
java -cp "out:lib/asm.jar" Main input.jar output.jar --indirection
java -cp "out:lib/asm.jar" Main input.jar output.jar --control-flow
java -cp "out:lib/asm.jar" Main input.jar output.jar --all
```

The tool prints a short summary when it's done: how many classes it saw, how many
names it changed, how many calls it rerouted, and where it wrote the output.

## What the three transformations do

**Identifier renaming** (`--names`) replaces class, method and field names with
generated ones like `a8f31`. The tricky part is doing this without breaking the
program, so a few things are deliberately left alone: constructors and static
initializers, `main`, anything that overrides or implements a library method (think
`toString` or `Comparable.compareTo`), and synthetic/bridge members. Overridden
methods are renamed as a group so a method and the one that overrides it always end
up with the same new name. Debug info (line numbers, local variable names, the
source file attribute) is dropped along the way.

**Function indirection** (`--indirection`) takes direct calls to `public static`
methods and routes them through a generated dispatcher. Instead of calling
`MathUtil.classify(x)` directly, the call site hands the arguments plus a numeric id
to a dispatcher method, which switches on the id and forwards to the real method.
The dispatcher's signature mirrors the target's, so arguments and return values pass
straight through. Only public static methods are touched, which keeps everything
reachable and avoids access problems.

**Control-flow obfuscation** (`--control-flow`) adds an opaque predicate to the top
of each method — a condition that's always true (`(r | 1) != 0`) guarding a dead
branch that throws. The real body always runs, but a decompiler sees an extra
branch that looks meaningful. Constructors and static initializers are skipped
because the verifier has stricter rules about them.

## Before and after

Here's a small class and what it turns into with `--all`. The obfuscated version
below is the actual output decompiled back to Java (the random names and ids come
from a real run).

Before:

```java
public class Greeter {
    private String name;

    public Greeter(String name) {
        this.name = name;
    }

    public static String shout(String text) {
        return text.toUpperCase();
    }

    public String greet() {
        if (name.isEmpty()) {
            return shout("stranger");
        }
        return shout("hello, " + name);
    }
}
```

After:

```java
public class yc5fc4 {
    private String ndaea2;

    public yc5fc4(String text) {
        this.ndaea2 = text;
    }

    public static String o000ee(String text) {
        if ((-241329386 | 1) != 0) {              // opaque predicate, always true
            return text.toUpperCase();
        }
        throw new RuntimeException();             // dead branch, never runs
    }

    public String hf66ce() {
        if ((-1504389015 | 1) != 0) {
            if (this.ndaea2.isEmpty()) {
                return yc5fc4.d3b30f("stranger", 64156);        // was shout("stranger")
            }
            return yc5fc4.d3b30f("hello, " + this.ndaea2, 30884); // was shout("hello, " + name)
        }
        throw new RuntimeException();
    }

    // generated dispatcher: picks the real method from the id, then forwards to it
    public static String d3b30f(String arg, int id) {
        if ((485970323 | 1) != 0) {
            switch (id) {
                case 30884: return yc5fc4.o000ee(arg);
                case 64156: return yc5fc4.o000ee(arg);
            }
            throw new IllegalStateException();
        }
        throw new RuntimeException();
    }
}
```

The class, field and methods were renamed, the two `shout(...)` calls now go through
the `d3b30f` dispatcher, and every method picked up an opaque predicate guarding a
dead branch. The behaviour is unchanged.

## Project layout

```
src/
  Main.java                  CLI: parse args, pick transformations
  JarProcessor.java          read the jar, run the passes, write the jar
  NameObfuscator.java        identifier renaming
  FunctionIndirection.java   static-call dispatcher
  ControlFlowObfuscator.java opaque predicates
lib/
  asm.jar                    bundled ASM (core + tree + commons + util)
input/                       put jars to obfuscate here (optional)
output/                      obfuscated jars land here (optional)
```

The passes share a list of ASM tree nodes: the jar is read once, each enabled pass
rewrites the nodes in place, and the result is written out at the end. Classes are
written with `COMPUTE_FRAMES`; since the renamed classes aren't on the JVM's
classpath, `JarProcessor` supplies its own class hierarchy so frames can still be
computed. Each class also gets a quick structural check on the way out.

## Trying it out

Compile any small program into a jar, obfuscate it, and run both versions — the
output should be identical. Something like:

```
javac -d classes MyApp.java
jar cfe myapp.jar MyApp -C classes .
java -jar myapp.jar

java -cp "out:lib/asm.jar" Main myapp.jar myapp-obf.jar
java -jar myapp-obf.jar
```
