# Anneal

A Fabric performance mod built to push the Minecraft experience on Apple silicon Macs.

Anneal brings a custom Apple Metal renderer, a new terrain engine for Apple GPU family 9 and newer, and CPU optimizations across the frame pipeline, independent from Sodium and other rendering mods.

Downloads and install guides are at [annealmc.com](https://annealmc.com), and all 3,308 benchmark runs on an M4 Mac mini are at [annealmc.com/benchmarks](https://annealmc.com/benchmarks/).

## Requirements

- Minecraft Java Edition 26.4.1 (and 26.3 on the `mc/26.3` branch)
- Apple silicon Mac running macOS 15 or newer
- Native arm64 Java 25
- Fabric Loader 0.20.1 or newer
- Fabric API 0.170.0+26.4.1 or newer

M1 and M2 Macs render terrain through Anneal's Metal backend. The custom terrain engine requires Apple GPU family 9 or newer (M3 or newer, A18 Pro). On unsupported machines, Anneal disables itself and Minecraft runs with the vanilla renderer.

## Install and compatibility

Install [Fabric Loader](https://fabricmc.net/use/installer/) and [Fabric API](https://modrinth.com/mod/fabric-api) for Minecraft 26.4.1, then drop the Anneal jar into your instance's `mods` folder.

Anneal replaces Sodium, Metallum, mcopt, and CiderLight and cannot run alongside them. Iris shader packs are not supported yet.

## Build from source

Building the native Metal library requires an Apple silicon Mac, a full Xcode installation (including its Metal toolchain), and Adoptium Temurin JDK 25.

Reproducible release builds use Java `25.0.4.1+1`, Xcode `27.1` (`27A9275`), macOS SDK `27.0`, and Apple Clang `21.0.0`. Set `JAVA_HOME` to that JDK and `DEVELOPER_DIR` to your Xcode `Contents/Developer` directory:

```sh
./gradlew assemble -PannealVersion=0.1.0-preview.2+mc26.4.1
```

The player jar is written to `build/libs/anneal-0.1.0-preview.2+mc26.4.1.jar`. Passing `-PannealVersion` with a release or preview version builds the player profile (`BuildProfile.DEVELOPMENT = false`) and excludes developer tooling; ordinary local builds produce a `-local` development jar.

## Verify a release

Every release page on [annealmc.com/releases](https://annealmc.com/releases/) publishes the jar's `SHA-256`, its `Ed25519` signature, and a signed `release.json` record.

1. **Check the SHA-256 hash** of the downloaded (or locally built) jar against the `SHA-256` shown on the release page:

```sh
shasum -a 256 anneal-0.1.0-preview.2+mc26.4.1.jar
```

2. **Verify the Ed25519 signature** using the signed `release.json` from the release page and a full JDK 25 in Terminal (using the public key pinned in [`ReleaseKey.java`](src/client/java/dev/anneal/client/update/ReleaseKey.java)). Save this as `VerifyAnneal.java`:

```java
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.*;
import java.util.*;
import java.util.regex.*;

public class VerifyAnneal {
    static final String PUBLIC_KEY = "MCowBQYDK2VwAyEAfRjK2u9YOFkS47dKbIokizbD6Cr5POKHYEu6ZHkmMMg=";

    static String str(String json, String key) {
        var m = Pattern.compile("\"" + key + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        if (!m.find()) throw new IllegalArgumentException("missing " + key);
        return m.group(1);
    }

    static long num(String json, String key) {
        var m = Pattern.compile("\"" + key + "\"\\s*:\\s*([0-9]+)").matcher(json);
        if (!m.find()) throw new IllegalArgumentException("missing " + key);
        return Long.parseLong(m.group(1));
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) throw new IllegalArgumentException("usage: VerifyAnneal.java <release.json> <anneal.jar>");
        String json = Files.readString(Path.of(args[0]), StandardCharsets.UTF_8);
        if (num(json, "format") != 1) throw new SecurityException("unsupported format");
        String version = str(json, "version"), mc = str(json, "minecraft"), channel = str(json, "channel");
        String file = str(json, "file"), sha = str(json, "sha256"), sigB64 = str(json, "signature");
        if (!"stable".equals(channel) && !"preview".equals(channel)) throw new SecurityException("invalid channel");
        long size = num(json, "size");
        byte[] jar = Files.readAllBytes(Path.of(args[1]));
        if (jar.length != size) throw new SecurityException("size mismatch");
        String actualSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jar));
        if (!actualSha.equals(sha)) throw new SecurityException("SHA-256 mismatch");
        byte[] msg = ("anneal-release-signature-1\nversion=" + version + "\nminecraft=" + mc
            + "\nchannel=" + channel + "\nfile=" + file + "\nsize=" + size + "\nsha256=" + sha + "\n")
            .getBytes(StandardCharsets.US_ASCII);
        byte[] sig = Base64.getDecoder().decode(sigB64);
        if (sig.length != 64) throw new SecurityException("invalid signature length");
        var key = KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(PUBLIC_KEY)));
        var v = Signature.getInstance("Ed25519");
        v.initVerify(key);
        v.update(msg);
        if (!v.verify(sig)) throw new SecurityException("invalid signature");
        System.out.println("OK " + file + " " + version);
    }
}
```

Then run:

```sh
java VerifyAnneal.java release.json 'anneal-0.1.0-preview.2+mc26.4.1.jar'
```

This runs the same size, SHA-256, and Ed25519 verification that Anneal's in-game updater performs, without executing the downloaded jar.

## Feedback

Expect bugs in preview releases. If you hit a crash, stutter, or visual glitch, use `Status → Send Report` inside Anneal settings, open a [GitHub issue](https://github.com/Gusarich/anneal/issues), or email `hello@annealmc.com`.

Released under the [MIT license](LICENSE).
