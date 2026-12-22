import io.github.yuroyami.archivekodec.crypto.CryptoProvider;
import io.github.yuroyami.archivekodec.crypto.builtin.BuiltInCryptoProvider;
import java.lang.module.ModuleDescriptor;
import java.util.Arrays;
import java.util.Optional;

/**
 * Runs with every published jar on the Java module path. Java refuses to start when two modules
 * hold the same package, so reaching main() shows that no two jars share one. The arguments are
 * the named modules to expect: the core first, then each module split from it, then io.
 */
public class ModulePathCheck {
    public static void main(String[] args) throws Exception {
        check(args.length > 2, "no module names given");
        ModuleLayer layer = ModuleLayer.boot();
        Module core = module(layer, args[0]);
        for (String name : Arrays.copyOfRange(args, 1, args.length)) {
            Module module = module(layer, name);
            ModuleDescriptor descriptor = module.getDescriptor();
            check(!descriptor.isAutomatic(), name + " is an automatic module, not one with a descriptor");
            check(!descriptor.exports().isEmpty(), name + " exports nothing");
            if (name.endsWith(".io")) {
                check(requires(descriptor, core.getName()), "io does not require the core");
            } else {
                check(requires(core.getDescriptor(), name), "the core does not require " + name);
            }
        }
        // The built-in AES lives in its own module, which the core requires.
        Module builtin = BuiltInCryptoProvider.class.getModule();
        check(builtin.getName().equals("io.github.yuroyami.archivekodec.crypto.builtin"), "BuiltInCryptoProvider is in " + builtin);
        // Loaded without initialization, so the cryptography-kotlin jars need not be present.
        Class<?> platform = Class.forName(
            "io.github.yuroyami.archivekodec.crypto.platform.CryptographyKotlinProvider", false, ModulePathCheck.class.getClassLoader());
        Module crypto = platform.getModule();
        check(crypto.isNamed() && crypto != core && crypto != builtin, "the crypto jar is not a module of its own: " + crypto);
        check(CryptoProvider.class.isAssignableFrom(platform), "CryptographyKotlinProvider does not implement CryptoProvider");
        // FIPS 197 appendix C.1, through the built-in provider.
        byte[] key = new byte[16];
        for (int i = 0; i < key.length; i++) key[i] = (byte) i;
        byte[] cipher = hex("00112233445566778899aabbccddeeff");
        BuiltInCryptoProvider.INSTANCE.aes(key).encryptBlocks(cipher, 0, cipher.length);
        check(Arrays.equals(cipher, hex("69c4e0d86a7b0430d8cdb78070b4c55a")), "the built-in AES gave the wrong block");
        System.out.println("Module path: " + args.length + " named modules and " + crypto.getName() + " load together");
    }

    private static Module module(ModuleLayer layer, String name) {
        Optional<Module> module = layer.findModule(name);
        check(module.isPresent(), name + " is not on the module path");
        return module.get();
    }

    private static boolean requires(ModuleDescriptor descriptor, String name) {
        return descriptor.requires().stream().anyMatch(r -> r.name().equals(name));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static byte[] hex(String text) {
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(text.substring(2 * i, 2 * i + 2), 16);
        return out;
    }
}
