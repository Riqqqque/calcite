package org.calcite.bedrock;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Calcite extracts just the native library. This class is compiled into that library
 * with digests for the exact Java components and identity provider from the same build.
 * Nothing in an upload or the runtime cache goes on the class path before verification.
 */
final class Bundle {
    private static final Path PLUGINS = Path.of("plugins").toAbsolutePath().normalize();
    private static final String TARGET = "@TARGET@";
    private static final String LIBRARY = "@LIBRARY@";
    private static final String PREFIX = "src/runtime/" + TARGET + "/";
    private static final int MAX_PACKAGE = 128 << 20;
    private static final int MAX_ADAPTER = 2 << 20;
    private static final int MAX_GEYSER = 64_193_493;

    private Bundle() {}

    private static Path checked(Path path, boolean directory) throws IOException {
        if (!(directory ? Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                        : Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                || !path.equals(path.toRealPath())) throw new IOException("Unsafe plugin path");
        return path;
    }

    private static Path directory(Path parent, String name) throws IOException {
        Path path = parent.resolve(name);
        try {
            Files.createDirectory(path);
        } catch (FileAlreadyExistsException existing) {
            // A normal restart reuses the verified files.
        }
        return checked(path, true);
    }

    private static String copy(InputStream input, OutputStream output, int maximum) throws IOException {
        MessageDigest hash;
        try {
            hash = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException missing) {
            throw new IOException(missing);
        }
        long start = System.nanoTime();
        byte[] buffer = new byte[32768];
        for (int n; (n = input.read(buffer)) != -1;) {
            if (stopRequested() || System.nanoTime() - start > 180_000_000_000L)
                throw new IOException("Installation stopped");
            maximum -= n;
            if (maximum < 0) throw new IOException("Component exceeds its size limit");
            hash.update(buffer, 0, n);
            output.write(buffer, 0, n);
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private static String digest(Path path, int maximum) throws IOException {
        try (InputStream stream = Files.newInputStream(checked(path, false), LinkOption.NOFOLLOW_LINKS)) {
            return copy(stream, OutputStream.nullOutputStream(), maximum);
        }
    }

    private static Path component(ZipFile zip, String name, String hash, int maximum, Path cache)
            throws IOException {
        ZipEntry entry = zip.getEntry(name);
        if (entry == null || entry.getSize() <= 0 || entry.getSize() > maximum)
            throw new IOException("Missing or oversized runtime component");
        Path file = cache.resolve(hash + ".jar");
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            Path temp = Files.createTempFile(cache, "install-", ".tmp");
            try {
                try (InputStream in = zip.getInputStream(entry);
                     OutputStream out = Files.newOutputStream(temp, LinkOption.NOFOLLOW_LINKS)) {
                    if (!copy(in, out, maximum).equals(hash)) throw new IOException("Component mismatch");
                }
                Files.move(temp, file);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        if (!digest(file, maximum).equals(hash)) throw new IOException("Invalid runtime cache");
        return file;
    }

    // Direct downloads may be named for their SHA-256. Use a release-specific member
    // to find each package, never the order of files or a partial plugin name.
    private static Path find(String member) throws IOException {
        Path match = null;
        try (var entries = Files.newDirectoryStream(checked(PLUGINS, true), "*.calcite")) {
            for (Path path : entries) {
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        || Files.size(path) > MAX_PACKAGE) continue;
                try (ZipFile zip = new ZipFile(checked(path, false).toFile())) {
                    if (zip.getEntry(PREFIX + member) == null) continue;
                } catch (IOException unrelated) {
                    continue; // Calcite reports invalid packages to the operator.
                }
                if (match != null) throw new IOException("Multiple Bedrock packages");
                match = path;
            }
        }
        if (match == null) throw new IOException("Missing Bedrock package");
        return match;
    }

    private static native boolean stopRequested();

    private static final String GEYSER_URL =
            "https://download.geysermc.org/v2/projects/geyserpreview/versions/pr.7018/builds/398/downloads/standalone";
    private static final String GEYSER_HASH = "@GEYSER@";

    private static Path geyser(boolean allowDownload) throws IOException {
        Path folder = checked(PLUGINS.resolve("bedrock"), true);
        Path file = folder.resolve("geyser.jar");
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            if (!allowDownload) {
                System.err.println("[Bedrock] Download disabled. Install Geyser preview 398 as plugins/bedrock/geyser.jar.");
                throw new IOException("Geyser missing");
            }
            System.err.println("[Bedrock] Downloading Geyser preview 398 from download.geysermc.org (61 MiB).");
            var request = (javax.net.ssl.HttpsURLConnection) java.net.URI.create(GEYSER_URL).toURL().openConnection();
            request.setUseCaches(false);
            request.setInstanceFollowRedirects(false);
            request.setRequestProperty("User-Agent", "Calcite-Bedrock-Bridge/0.3.0");
            request.setConnectTimeout(2400);
            request.setReadTimeout(2400);
            Path temp = Files.createTempFile(folder, "geyser-", ".tmp");
            try {
                if (request.getResponseCode() != 200 || (request.getContentLengthLong() != -1 &&
                        request.getContentLengthLong() != MAX_GEYSER))
                    throw new IOException("Unexpected Geyser response");
                try (InputStream in = request.getInputStream();
                     OutputStream out = Files.newOutputStream(temp, LinkOption.NOFOLLOW_LINKS)) {
                    if (!copy(in, out, MAX_GEYSER).equals(GEYSER_HASH))
                        throw new IOException("Wrong Geyser version");
                }
                Files.move(temp, file);
            } catch (IOException failed) {
                System.err.println("[Bedrock] Geyser download failed. Install the exact preview manually or restart to retry.");
                throw failed;
            } finally {
                request.disconnect();
                Files.deleteIfExists(temp);
            }
        }
        if (!digest(file, MAX_GEYSER).equals(GEYSER_HASH)) {
            System.err.println("[Bedrock] Wrong plugins/bedrock/geyser.jar. Move it aside and install preview 398.");
            throw new IOException("Invalid Geyser cache");
        }
        return file;
    }

    static Class<?> load(boolean allowDownload, boolean javaLogin) throws Exception {
        Path cache = directory(directory(PLUGINS, "bedrock"), "runtime");
        Path library = null;
        Path identity = null;
        if (!javaLogin) {
            Path provider = find("identity.jar");
            library = Path.of("cache", "plugins", "bundles", digest(provider, MAX_PACKAGE), LIBRARY)
                    .toAbsolutePath().normalize();
            if (!digest(library, MAX_PACKAGE).equals("@NATIVE@"))
                throw new IOException("Wrong identity provider build");
            try (ZipFile zip = new ZipFile(provider.toFile())) {
                identity = component(zip, PREFIX + "identity.jar", "@IDENTITY@", MAX_ADAPTER, cache);
            }
        }
        Path bridge;
        try (ZipFile zip = new ZipFile(find("bridge.jar").toFile())) {
            bridge = component(zip, PREFIX + "bridge.jar", "@BRIDGE@", MAX_ADAPTER, cache);
        }
        Path geyser = geyser(allowDownload);
        // The adapter provides the local-only skin policy. It must precede Geyser.
        var urls = new java.util.ArrayList<URL>();
        urls.add(bridge.toUri().toURL());
        urls.add(geyser.toUri().toURL());
        if (!javaLogin) urls.add(identity.toUri().toURL());
        var loader = new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
        Thread.currentThread().setContextClassLoader(loader);
        if (!javaLogin) {
            Class<?> account = loader.loadClass("org.calcite.bedrock.Identity");
            account.getMethod("bundledLibrary", Path.class).invoke(null, library);
        }
        return loader.loadClass("org.calcite.bedrock.Bootstrap");
    }
}
