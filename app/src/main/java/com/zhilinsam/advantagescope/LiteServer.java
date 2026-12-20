package com.zhilinsam.advantagescope;

import android.content.Context;
import android.content.res.AssetManager;
import android.net.Uri;
import android.util.Log;

import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * In-app port of AdvantageScope's lite/lite_server.py.
 *
 * Serves the bundled Lite web app, assets, uploaded custom assets and app-local log files on
 * 127.0.0.1. It is started automatically by MainActivity so the APK contains both the Lite server
 * and the WebView client.
 */
final class LiteServer {
    private static final String TAG = "AScopeLiteServer";
    private static final int PREFERRED_PORT = 5808;
    private static final int PORT_ATTEMPTS = 20;
    private static final int MAX_UPLOAD_BYTES = 256 * 1024 * 1024;
    private static final String[] ALLOWED_LOG_SUFFIXES = {".wpilog", ".wpilogxz", ".rlog", ".log"};

    private final Context context;
    private final AssetManager assets;
    private final File extraAssetsDir;
    private final List<File> logRoots = new ArrayList<>();
    private final Object assetIndexLock = new Object();

    private volatile ServerSocket serverSocket;
    private volatile ExecutorService executor;
    private volatile int port = -1;
    private volatile String assetIndexCache = null;

    LiteServer(Context context) {
        this.context = context.getApplicationContext();
        this.assets = this.context.getAssets();
        this.extraAssetsDir = new File(this.context.getFilesDir(), "ascope_assets");
        if (!extraAssetsDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            extraAssetsDir.mkdirs();
        }

        File internalLogs = new File(this.context.getFilesDir(), "logs");
        if (!internalLogs.exists()) {
            //noinspection ResultOfMethodCallIgnored
            internalLogs.mkdirs();
        }
        logRoots.add(internalLogs);

        File externalFiles = this.context.getExternalFilesDir(null);
        if (externalFiles != null) {
            File externalLogs = new File(externalFiles, "logs");
            if (!externalLogs.exists()) {
                //noinspection ResultOfMethodCallIgnored
                externalLogs.mkdirs();
            }
            logRoots.add(externalLogs);
        }
    }

    /** Starts the server and returns the local port it is listening on. */
    int start() throws IOException {
        if (serverSocket != null) return port;

        ServerSocket bound = null;
        int selectedPort = -1;
        for (int i = 0; i < PORT_ATTEMPTS && bound == null; i++) {
            int candidate = PREFERRED_PORT + i;
            try {
                bound = bind(candidate);
                selectedPort = candidate;
            } catch (IOException e) {
                Log.w(TAG, "Port " + candidate + " unavailable, trying next");
            }
        }
        if (bound == null) {
            // Extremely unlikely: fall back to an ephemeral port.
            bound = bind(0);
            selectedPort = bound.getLocalPort();
        }

        ServerSocket listener = bound;
        serverSocket = listener;
        port = selectedPort;
        ExecutorService workers = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "LiteServerWorker");
            thread.setDaemon(true);
            return thread;
        });
        executor = workers;

        Thread acceptThread = new Thread(() -> {
            while (!listener.isClosed()) {
                try {
                    Socket client = listener.accept();
                    try {
                        workers.execute(() -> handleClient(client));
                    } catch (RejectedExecutionException e) {
                        try {
                            client.close();
                        } catch (IOException ignored) {
                        }
                    }
                } catch (IOException e) {
                    if (!listener.isClosed()) {
                        Log.w(TAG, "Accept failed", e);
                    }
                }
            }
        }, "LiteServerAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        Log.i(TAG, "Serving AdvantageScope Lite on http://127.0.0.1:" + port + "/");
        return port;
    }

    void stop() {
        ServerSocket socket = serverSocket;
        serverSocket = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
        ExecutorService workers = executor;
        executor = null;
        if (workers != null) {
            workers.shutdownNow();
        }
        port = -1;
    }

    private static ServerSocket bind(int candidatePort) throws IOException {
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        try {
            socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), candidatePort), 64);
            return socket;
        } catch (IOException e) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            throw e;
        }
    }

    private void handleClient(Socket socket) {
        try (Socket client = socket) {
            client.setSoTimeout(30000);
            InputStream in = client.getInputStream();
            OutputStream out = client.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                sendError(out, 400, "Bad Request");
                return;
            }
            String method = parts[0].toUpperCase(Locale.ROOT);
            String rawTarget = parts[1];

            Map<String, String> headers = new LinkedHashMap<>();
            String headerLine;
            while ((headerLine = readLine(in)) != null && !headerLine.isEmpty()) {
                int colon = headerLine.indexOf(':');
                if (colon > 0) {
                    headers.put(
                        headerLine.substring(0, colon).trim().toLowerCase(Locale.ROOT),
                        headerLine.substring(colon + 1).trim()
                    );
                }
            }

            String rawPath = rawTarget;
            String query = "";
            int queryStart = rawTarget.indexOf('?');
            if (queryStart >= 0) {
                rawPath = rawTarget.substring(0, queryStart);
                query = rawTarget.substring(queryStart + 1);
            }
            String path;
            try {
                path = Uri.decode(rawPath);
            } catch (Exception e) {
                path = rawPath;
            }
            if (!path.startsWith("/")) path = "/" + path;
            int fragment = path.indexOf('#');
            if (fragment >= 0) path = path.substring(0, fragment);

            boolean head = method.equals("HEAD");
            if (method.equals("GET") || head) {
                if (path.equals("/assets") || path.equals("/assets/")) {
                    sendBytes(
                        out,
                        200,
                        "application/json; charset=utf-8",
                        buildAssetIndex().getBytes(StandardCharsets.UTF_8),
                        head
                    );
                } else if (path.startsWith("/assets/")) {
                    serveAsset(out, head, path.substring("/assets/".length()));
                } else if (path.equals("/logs") || path.equals("/logs/")) {
                    String json = listLogs(query);
                    if (json == null) sendError(out, 404, "Requested folder does not exist");
                    else {
                        sendBytes(
                            out,
                            200,
                            "application/json; charset=utf-8",
                            json.getBytes(StandardCharsets.UTF_8),
                            head
                        );
                    }
                } else if (path.startsWith("/logs/")) {
                    serveLog(out, head, path.substring("/logs/".length()), query);
                } else if (path.startsWith("/bundledAssets")) {
                    sendError(out, 404, "Not Found");
                } else {
                    serveStatic(out, head, path);
                }
            } else if (method.equals("POST") && path.startsWith("/uploadAsset")) {
                handleUpload(in, out, headers);
            } else {
                sendError(out, 405, "Method Not Allowed");
            }
        } catch (Exception e) {
            Log.d(TAG, "Client request ended: " + e.getMessage());
        }
    }

    private void handleUpload(InputStream in, OutputStream out, Map<String, String> headers) throws IOException {
        String contentType = headers.get("content-type");
        if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("multipart/form-data")) {
            sendError(out, 400, "Expected multipart/form-data");
            return;
        }
        String boundary = null;
        for (String segment : contentType.split(";")) {
            String trimmed = segment.trim();
            if (trimmed.toLowerCase(Locale.ROOT).startsWith("boundary=")) {
                boundary = trimmed.substring("boundary=".length()).trim();
                if (boundary.startsWith("\"") && boundary.endsWith("\"") && boundary.length() >= 2) {
                    boundary = boundary.substring(1, boundary.length() - 1);
                }
            }
        }
        if (boundary == null || boundary.isEmpty()) {
            sendError(out, 400, "Missing multipart boundary");
            return;
        }

        long contentLength;
        try {
            contentLength = Long.parseLong(headers.get("content-length"));
        } catch (Exception e) {
            sendError(out, 411, "Content-Length required");
            return;
        }
        if (contentLength < 0 || contentLength > MAX_UPLOAD_BYTES) {
            sendError(out, 413, "Payload Too Large");
            return;
        }

        byte[] body = readExactly(in, (int) contentLength);
        UploadPart part = extractFirstFilePart(body, boundary);
        if (part == null) {
            sendError(out, 400, "Missing file part");
            return;
        }

        String baseName = part.filename.replace('\\', '/');
        int slash = baseName.lastIndexOf('/');
        if (slash >= 0) baseName = baseName.substring(slash + 1);
        if (
            baseName.startsWith(".") ||
            baseName.length() <= 4 ||
            !baseName.toLowerCase(Locale.ROOT).endsWith(".zip")
        ) {
            sendError(out, 400, "Uploaded asset must be a zip");
            return;
        }

        File uploadRoot = new File(context.getCacheDir(), "ascope-upload-" + System.nanoTime());
        try {
            if (!uploadRoot.mkdirs()) throw new IOException("Could not create upload directory");
            File zipFile = new File(uploadRoot, "asset.zip");
            try (FileOutputStream zipOut = new FileOutputStream(zipFile)) {
                zipOut.write(part.data);
            }

            File tempAssets = new File(uploadRoot, "AS_TEMP");
            if (!tempAssets.mkdirs()) throw new IOException("Could not create extraction directory");
            extractZip(zipFile, tempAssets);
            processNestedZips(tempAssets, 0);

            List<File> assetDirs = new ArrayList<>();
            collectAssetDirs(tempAssets, assetDirs);
            for (File assetDir : assetDirs) {
                String name = assetDir.getName();
                if (name.equals("AS_TEMP") || name.startsWith(".")) continue;
                File destination = resolveChild(extraAssetsDir, name);
                if (destination == null) continue;
                copyDirectory(assetDir, destination);
            }
            assetIndexCache = null;
            sendBytes(out, 200, "text/plain; charset=utf-8", new byte[0], false);
        } catch (Exception e) {
            Log.e(TAG, "Asset upload failed", e);
            sendError(out, 500, "Asset upload failed");
        } finally {
            deleteRecursive(uploadRoot);
        }
    }

    private String listLogs(String query) {
        String folderParam = getQueryParam(query, "folder");
        if (folderParam == null || folderParam.isEmpty()) return "[]";
        File folder = resolveAllowedLogFolder(folderParam);
        if (folder == null || !folder.isDirectory()) return null;

        File[] children = folder.listFiles();
        List<File> files = new ArrayList<>();
        if (children != null) {
            for (File child : children) {
                if (child.isFile() && !child.getName().startsWith(".") && hasAllowedLogSuffix(child.getName())) {
                    files.add(child);
                }
            }
        }
        files.sort(Comparator.comparing(File::getName));
        StringBuilder json = new StringBuilder();
        json.append('[');
        for (int i = 0; i < files.size(); i++) {
            File file = files.get(i);
            if (i > 0) json.append(',');
            json.append("{\"name\":");
            appendJsonString(json, file.getName());
            json.append(",\"size\":").append(file.length()).append('}');
        }
        json.append(']');
        return json.toString();
    }

    private void serveLog(OutputStream out, boolean head, String filename, String query) throws IOException {
        String folderParam = getQueryParam(query, "folder");
        File folder = folderParam == null ? null : resolveAllowedLogFolder(folderParam);
        if (folder == null || !folder.isDirectory()) {
            sendError(out, 404, "Not Found");
            return;
        }
        if (
            filename.isEmpty() ||
            filename.contains("/") ||
            filename.contains("\\") ||
            filename.startsWith(".") ||
            filename.contains("..") ||
            !hasAllowedLogSuffix(filename)
        ) {
            sendError(out, 404, "Not Found");
            return;
        }
        File file = resolveChild(folder, filename);
        if (file == null || !file.isFile()) {
            sendError(out, 404, "Not Found");
            return;
        }
        sendFile(out, 200, "application/octet-stream", file, head);
    }

    private void serveAsset(OutputStream out, boolean head, String relativePath) throws IOException {
        if (!isSafeRelativePath(relativePath)) {
            sendError(out, 404, "Not Found");
            return;
        }
        File extra = resolveChild(extraAssetsDir, relativePath);
        if (extra != null && extra.isFile()) {
            sendFile(out, 200, contentType(relativePath), extra, head);
            return;
        }
        byte[] data = readAsset("bundledAssets/" + relativePath);
        if (data != null) {
            sendBytes(out, 200, contentType(relativePath), data, head);
        } else {
            sendError(out, 404, "Not Found");
        }
    }

    private void serveStatic(OutputStream out, boolean head, String path) throws IOException {
        String fullPath = path;
        if (fullPath.equals("/")) fullPath = "/index.html";
        else if (fullPath.endsWith("/")) fullPath += "index.html";
        String relativePath = fullPath.substring(1);
        if (!isSafeRelativePath(relativePath)) {
            sendError(out, 404, "Not Found");
            return;
        }
        byte[] data = readAsset(relativePath);
        if (data == null && !relativePath.contains(".")) {
            data = readAsset(relativePath + "/index.html");
        }
        if (data != null) {
            sendBytes(out, 200, contentType(relativePath), data, head);
        } else {
            sendError(out, 404, "Not Found");
        }
    }

    private String buildAssetIndex() {
        synchronized (assetIndexLock) {
            if (assetIndexCache != null) return assetIndexCache;
            LinkedHashMap<String, String> index = new LinkedHashMap<>();
            collectApkAssets("bundledAssets", "", index);
            collectFileAssets(extraAssetsDir, "", index);

            StringBuilder json = new StringBuilder();
            json.append('{');
            boolean first = true;
            for (Map.Entry<String, String> entry : index.entrySet()) {
                if (!first) json.append(',');
                first = false;
                appendJsonString(json, entry.getKey());
                json.append(':');
                if (entry.getValue() == null) json.append("null");
                else json.append(entry.getValue());
            }
            json.append('}');
            assetIndexCache = json.toString();
            return assetIndexCache;
        }
    }

    private void collectApkAssets(String assetDir, String relativePrefix, Map<String, String> index) {
        String[] children;
        try {
            children = assets.list(assetDir);
        } catch (IOException e) {
            return;
        }
        if (children == null) return;
        for (String child : children) {
            if (child.startsWith(".")) continue;
            String assetPath = assetDir.isEmpty() ? child : assetDir + "/" + child;
            String relative = relativePrefix.isEmpty() ? child : relativePrefix + "/" + child;
            String[] sub;
            try {
                sub = assets.list(assetPath);
            } catch (IOException e) {
                sub = new String[0];
            }
            if (sub != null && sub.length > 0) {
                collectApkAssets(assetPath, relative, index);
            } else if (relative.endsWith("config.json")) {
                index.put(relative, configJsonValue(readAssetText(assetPath)));
            } else {
                index.put(relative, null);
            }
        }
    }

    private void collectFileAssets(File dir, String relativePrefix, Map<String, String> index) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.getName().startsWith(".")) continue;
            String relative = relativePrefix.isEmpty() ? child.getName() : relativePrefix + "/" + child.getName();
            if (child.isDirectory()) {
                collectFileAssets(child, relative, index);
            } else if (relative.endsWith("config.json")) {
                index.put(relative, configJsonValue(readTextFile(child)));
            } else {
                index.put(relative, null);
            }
        }
    }

    private static String configJsonValue(String text) {
        if (text == null) return null;
        try {
            new JSONTokener(text).nextValue();
            return text.trim();
        } catch (Exception e) {
            return null;
        }
    }

    private File resolveAllowedLogFolder(String folder) {
        try {
            File candidate = new File(folder).getCanonicalFile();
            for (File root : logRoots) {
                String rootPath = root.getCanonicalPath();
                String candidatePath = candidate.getPath();
                if (
                    candidatePath.equals(rootPath) ||
                    candidatePath.startsWith(rootPath + File.separator)
                ) {
                    return candidate;
                }
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private void processNestedZips(File dir, int depth) {
        if (depth > 8) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                processNestedZips(child, depth + 1);
            } else if (child.getName().toLowerCase(Locale.ROOT).endsWith(".zip") && child.getName().length() > 4) {
                File destination = new File(
                    child.getParentFile(),
                    child.getName().substring(0, child.getName().length() - 4)
                );
                try {
                    if (destination.mkdirs() || destination.isDirectory()) {
                        extractZip(child, destination);
                        //noinspection ResultOfMethodCallIgnored
                        child.delete();
                        processNestedZips(destination, depth + 1);
                    }
                } catch (IOException e) {
                    Log.e(TAG, "Nested zip extraction failed", e);
                }
            }
        }
    }

    private void collectAssetDirs(File dir, List<File> result) {
        if (dir == null || !dir.isDirectory()) return;
        if (new File(dir, "config.json").isFile()) {
            result.add(dir);
        }
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) collectAssetDirs(child, result);
        }
    }

    private static void extractZip(File zipFile, File destination) throws IOException {
        String destinationPath = destination.getCanonicalPath();
        try (ZipInputStream zip = new ZipInputStream(new FileInputStream(zipFile))) {
            ZipEntry entry;
            byte[] buffer = new byte[32 * 1024];
            while ((entry = zip.getNextEntry()) != null) {
                File target = new File(destination, entry.getName());
                String targetPath = target.getCanonicalPath();
                if (
                    !targetPath.equals(destinationPath) &&
                    !targetPath.startsWith(destinationPath + File.separator)
                ) {
                    continue;
                }
                if (entry.isDirectory()) {
                    //noinspection ResultOfMethodCallIgnored
                    target.mkdirs();
                } else {
                    File parent = target.getParentFile();
                    if (parent != null) {
                        //noinspection ResultOfMethodCallIgnored
                        parent.mkdirs();
                    }
                    try (FileOutputStream output = new FileOutputStream(target)) {
                        int read;
                        while ((read = zip.read(buffer)) != -1) {
                            output.write(buffer, 0, read);
                        }
                    }
                }
                zip.closeEntry();
            }
        }
    }

    private static void copyDirectory(File source, File destination) throws IOException {
        if (!source.isDirectory()) throw new IOException("Not a directory: " + source);
        if (!destination.exists() && !destination.mkdirs()) {
            throw new IOException("Could not create directory: " + destination);
        }
        File[] children = source.listFiles();
        if (children == null) return;
        for (File child : children) {
            File target = new File(destination, child.getName());
            if (child.isDirectory()) {
                copyDirectory(child, target);
            } else {
                try (InputStream in = new FileInputStream(child); OutputStream out = new FileOutputStream(target)) {
                    copy(in, out);
                }
            }
        }
    }

    private static void deleteRecursive(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursive(child);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        file.delete();
    }

    private byte[] readAsset(String assetPath) {
        try (InputStream in = assets.open(assetPath)) {
            return readAll(in);
        } catch (IOException e) {
            return null;
        }
    }

    private String readAssetText(String assetPath) {
        byte[] data = readAsset(assetPath);
        return data == null ? null : new String(data, StandardCharsets.UTF_8);
    }

    private static String readTextFile(File file) {
        try (InputStream in = new FileInputStream(file)) {
            return new String(readAll(in), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    private static String getQueryParam(String query, String name) {
        if (query == null || query.isEmpty()) return null;
        try {
            return Uri.parse("http://localhost/?" + query).getQueryParameter(name);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isSafeRelativePath(String path) {
        if (path == null || path.isEmpty()) return false;
        String[] parts = path.split("/");
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".") || part.equals("..") || part.contains("\\")) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasAllowedLogSuffix(String filename) {
        for (String suffix : ALLOWED_LOG_SUFFIXES) {
            if (filename.endsWith(suffix)) return true;
        }
        return false;
    }

    private static File resolveChild(File root, String relativePath) {
        try {
            File base = root.getCanonicalFile();
            File target = new File(base, relativePath).getCanonicalFile();
            String basePath = base.getPath();
            String targetPath = target.getPath();
            if (
                targetPath.equals(basePath) ||
                targetPath.startsWith(basePath + File.separator)
            ) {
                return target;
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private static UploadPart extractFirstFilePart(byte[] body, String boundary) {
        byte[] delimiter = ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        int position = indexOf(body, delimiter, 0);
        if (position < 0) return null;
        position += delimiter.length;
        if (startsWith(body, position, "\r\n")) position += 2;
        else if (startsWith(body, position, "--")) return null;

        byte[] headerEndMarker = "\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1);
        int headerEnd = indexOf(body, headerEndMarker, position);
        if (headerEnd < 0) return null;

        String headers = new String(body, position, headerEnd - position, StandardCharsets.UTF_8);
        String filename = null;
        for (String line : headers.split("\r\n")) {
            if (line.toLowerCase(Locale.ROOT).startsWith("content-disposition:")) {
                int filenameIndex = line.indexOf("filename=");
                if (filenameIndex >= 0) {
                    String value = line.substring(filenameIndex + "filename=".length()).trim();
                    if (value.startsWith("\"")) {
                        int closingQuote = value.indexOf('"', 1);
                        if (closingQuote > 0) filename = value.substring(1, closingQuote);
                    } else {
                        int semicolon = value.indexOf(';');
                        filename = semicolon >= 0 ? value.substring(0, semicolon) : value;
                    }
                }
            }
        }
        if (filename == null) return null;

        int dataStart = headerEnd + headerEndMarker.length;
        byte[] closing = ("\r\n--" + boundary).getBytes(StandardCharsets.ISO_8859_1);
        int dataEnd = indexOf(body, closing, dataStart);
        if (dataEnd < 0) return null;
        return new UploadPart(filename, Arrays.copyOfRange(body, dataStart, dataEnd));
    }

    private static int indexOf(byte[] data, byte[] pattern, int from) {
        if (pattern.length == 0) return from;
        outer:
        for (int i = Math.max(0, from); i <= data.length - pattern.length; i++) {
            for (int j = 0; j < pattern.length; j++) {
                if (data[i + j] != pattern[j]) continue outer;
            }
            return i;
        }
        return -1;
    }

    private static boolean startsWith(byte[] data, int offset, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.ISO_8859_1);
        if (offset < 0 || offset + bytes.length > data.length) return false;
        for (int i = 0; i < bytes.length; i++) {
            if (data[offset + i] != bytes[i]) return false;
        }
        return true;
    }

    private static void appendJsonString(StringBuilder builder, String value) {
        builder.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    builder.append("\\\"");
                    break;
                case '\\':
                    builder.append("\\\\");
                    break;
                case '\n':
                    builder.append("\\n");
                    break;
                case '\r':
                    builder.append("\\r");
                    break;
                case '\t':
                    builder.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        builder.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        builder.append(c);
                    }
                    break;
            }
        }
        builder.append('"');
    }

    private static String contentType(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".html") || lower.endsWith(".htm")) return "text/html; charset=utf-8";
        if (lower.endsWith(".js") || lower.endsWith(".mjs")) return "application/javascript; charset=utf-8";
        if (lower.endsWith(".css")) return "text/css; charset=utf-8";
        if (lower.endsWith(".json") || lower.endsWith(".map")) return "application/json; charset=utf-8";
        if (lower.endsWith(".wasm")) return "application/wasm";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".gif")) return "image/gif";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".ico")) return "image/x-icon";
        if (lower.endsWith(".glb")) return "model/gltf-binary";
        if (lower.endsWith(".gltf")) return "model/gltf+json";
        if (lower.endsWith(".woff")) return "font/woff";
        if (lower.endsWith(".woff2")) return "font/woff2";
        if (lower.endsWith(".ttf")) return "font/ttf";
        if (lower.endsWith(".otf")) return "font/otf";
        if (lower.endsWith(".txt")) return "text/plain; charset=utf-8";
        if (lower.endsWith(".csv")) return "text/csv; charset=utf-8";
        if (lower.endsWith(".xml")) return "application/xml; charset=utf-8";
        return "application/octet-stream";
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[32 * 1024];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static byte[] readExactly(InputStream in, int length) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(data, offset, length - offset);
            if (read < 0) throw new EOFException("Unexpected end of upload");
            offset += read;
        }
        return data;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') buffer.write(b);
            if (buffer.size() > 16384) break;
        }
        if (b == -1 && buffer.size() == 0) return null;
        return buffer.toString("UTF-8");
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[32 * 1024];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
    }

    private static void writeHead(OutputStream out, int code, String contentType, long length) throws IOException {
        String status;
        switch (code) {
            case 200:
                status = "OK";
                break;
            case 400:
                status = "Bad Request";
                break;
            case 404:
                status = "Not Found";
                break;
            case 405:
                status = "Method Not Allowed";
                break;
            case 411:
                status = "Length Required";
                break;
            case 413:
                status = "Payload Too Large";
                break;
            default:
                status = "Internal Server Error";
                break;
        }
        String headers =
            "HTTP/1.1 " + code + " " + status + "\r\n" +
            "Content-Type: " + contentType + "\r\n" +
            "Content-Length: " + length + "\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.ISO_8859_1));
    }

    private static void sendBytes(
        OutputStream out,
        int code,
        String contentType,
        byte[] body,
        boolean head
    ) throws IOException {
        writeHead(out, code, contentType, body.length);
        if (!head) out.write(body);
        out.flush();
    }

    private static void sendFile(
        OutputStream out,
        int code,
        String contentType,
        File file,
        boolean head
    ) throws IOException {
        writeHead(out, code, contentType, file.length());
        if (!head) {
            try (InputStream in = new FileInputStream(file)) {
                copy(in, out);
            }
        }
        out.flush();
    }

    private static void sendError(OutputStream out, int code, String message) throws IOException {
        sendBytes(out, code, "text/plain; charset=utf-8", message.getBytes(StandardCharsets.UTF_8), false);
    }

    private static final class UploadPart {
        final String filename;
        final byte[] data;

        UploadPart(String filename, byte[] data) {
            this.filename = filename;
            this.data = data;
        }
    }
}
