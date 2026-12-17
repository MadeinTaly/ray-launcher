package dev.raylauncher;

import android.content.res.AssetManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** The files the remote server hands out without a key: the page, its font and card, the APK, skin art. */
final class RemoteAssets {
    private final DimService service;
    private final AssetManager assets;

    RemoteAssets(DimService service) {
        this.service = service;
        this.assets = service.getAssets();
    }

    /** The remote's Cinema buttons font (SIL OFL): a font, no key. */
    void font(OutputStream out) throws IOException {
        byte[] font = null;
        try { font = assetBytes("fonts/ChakraPetch-SemiBold.ttf"); } catch (IOException missing) { }
        if (font == null) RemoteServer.send(out, 404, "text/plain", "not found");
        else RemoteServer.send(out, 200, "font/ttf", font);
    }

    void page(OutputStream out) throws IOException {
        RemoteServer.send(out, 200, "text/html; charset=utf-8", asset("ray.html"));
    }

    void card(OutputStream out) throws IOException {
        RemoteServer.send(out, 200, "image/svg+xml", assetBytes("card.svg"));
    }

    /** path is /skins/<id>/remote.webp or preview.webp. */
    void skinArt(OutputStream out, String path, String query) throws IOException {
        String[] seg = path.split("/");
        RaySkin skin = RaySkin.get(service, seg[2]);
        try {
            if (skin == null) throw new IOException();
            String file = seg[3]; // remote.webp?m=day|night: the art of that variant
            if (file.startsWith("remote") && query.matches("m=(day|night)")) file = skin.forMode(query.endsWith("day")).remoteFile;
            RemoteServer.send(out, 200, "image/webp", RaySkin.bytes(skin.open(service, file), 4 << 20));
        } catch (IOException e) {
            RemoteServer.send(out, 404, "text/plain", "not found");
        }
    }

    /** Streams this app's own APK, so a phone can install the companion straight from the TV, offline. */
    void apk(OutputStream out) throws IOException {
        java.io.File apk = new java.io.File(service.getApplicationInfo().sourceDir);
        try (InputStream in = new java.io.FileInputStream(apk)) {
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.android.package-archive\r\n"
                    + "Content-Length: " + apk.length() + "\r\nContent-Disposition: attachment; filename=\"ray-launcher.apk\"\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        }
    }

    private String asset(String name) throws IOException {
        return new String(assetBytes(name), StandardCharsets.UTF_8);
    }

    private byte[] assetBytes(String name) throws IOException {
        try (InputStream a = assets.open(name)) {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = a.read(buf)) > 0) b.write(buf, 0, n);
            return b.toByteArray();
        }
    }
}
