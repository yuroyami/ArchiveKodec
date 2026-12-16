import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs the core's common tests, compiled for the JVM and dexed, on Android's runtime, where no
 * JUnit platform runs. kotlin.test's annotations are JUnit 5's on the JVM, so this finds them by
 * name: each class's @Test methods, each on a new instance between its @BeforeEach and @AfterEach
 * methods, skipping @Disabled. Prints one line per failure and a count, and exits 1 on any failure.
 *
 * Usage: Runner <file of class names, one per line>
 */
public final class Runner {
    private static boolean has(Method method, String annotation) {
        for (Annotation a : method.getAnnotations()) {
            if (a.annotationType().getName().equals(annotation)) return true;
        }
        return false;
    }

    private static List<Method> marked(Class<?> type, String annotation) {
        List<Method> methods = new ArrayList<>();
        for (Method method : type.getDeclaredMethods()) {
            if (has(method, annotation)) {
                method.setAccessible(true);
                methods.add(method);
            }
        }
        return methods;
    }

    public static void main(String[] args) throws Exception {
        List<String> names = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new FileReader(args[0]))) {
            for (String line; (line = reader.readLine()) != null; ) if (!line.trim().isEmpty()) names.add(line.trim());
        }
        int passed = 0, failed = 0, ignored = 0;
        for (String name : names) {
            Class<?> type = Class.forName(name);
            if (Modifier.isAbstract(type.getModifiers())) continue;
            List<Method> before = marked(type, "org.junit.jupiter.api.BeforeEach");
            List<Method> after = marked(type, "org.junit.jupiter.api.AfterEach");
            for (Method test : marked(type, "org.junit.jupiter.api.Test")) {
                if (has(test, "org.junit.jupiter.api.Disabled")) {
                    ignored++;
                    continue;
                }
                try {
                    Object instance = type.getDeclaredConstructor().newInstance();
                    try {
                        for (Method m : before) m.invoke(instance);
                        test.invoke(instance);
                    } finally {
                        for (Method m : after) m.invoke(instance);
                    }
                    passed++;
                } catch (Throwable error) {
                    Throwable cause = error instanceof InvocationTargetException ? error.getCause() : error;
                    failed++;
                    System.out.println("Failed " + type.getSimpleName() + "." + test.getName() + ": " + cause);
                }
            }
        }
        System.out.println(passed + " passed, " + failed + " failed, " + ignored + " ignored");
        System.exit(failed > 0 || passed == 0 ? 1 : 0);
    }
}
