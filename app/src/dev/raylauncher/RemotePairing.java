package dev.raylauncher;

import android.os.Handler;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;

/** The key-less pairing routes: the TV shows a code, the phone sends it back and receives the pairing key. */
final class RemotePairing {
    private final DimService service;
    private final Handler main;

    RemotePairing(DimService service, Handler main) {
        this.service = service;
        this.main = main;
    }

    /** No key: proves this is the paired TV, see PinGate.proof. */
    void proof(OutputStream out, HttpRequest r, Socket c) throws IOException {
        String nonce = "";
        try { nonce = new JSONObject(r.text()).optString("n"); } catch (JSONException bad) { }
        if (!nonce.matches("[0-9a-f]{16,64}")) RemoteServer.send(out, 400, "application/json", "{\"error\":\"nonce\"}");
        else RemoteServer.send(out, 200, "application/json", "{\"proof\":\"" + PinGate.proof(service.pairingKey(), nonce, c.getLocalAddress().getHostAddress()) + "\"}");
    }

    void start(OutputStream out) throws IOException {
        String pin = DimService.PAIR.start(System.currentTimeMillis());
        if (pin == null) RemoteServer.send(out, 429, "application/json", "{\"error\":\"wait\"}");
        else RemoteServer.send(out, 200, "application/json", "{\"ok\":true,\"shown\":" + pinOsd(pin) + "}");
    }

    void finish(OutputStream out, HttpRequest r, Socket c) throws IOException {
        String guess;
        try {
            guess = new JSONObject(r.text()).optString("pin");
        } catch (JSONException e) {
            RemoteServer.send(out, 400, "application/json", "{\"error\":\"bad json\"}");
            return;
        }
        long now = System.currentTimeMillis();
        String result = DimService.PAIR.finish(now, c.getInetAddress().getHostAddress(), guess);
        if (!DimService.PAIR.open(now)) pinOsd(null);
        if (result.equals("ok")) RemoteServer.send(out, 200, "application/json", "{\"k\":" + JSONObject.quote(service.pairingKey()) + "}");
        else RemoteServer.send(out, 403, "application/json", "{\"error\":\"" + result + "\"}");
    }

    /** The pairing code on the TV screen (null hides it); the overlay belongs to the main thread. */
    private boolean pinOsd(final String pin) {
        final Runnable popup = DimService.pairListener; // the home screen shows its own popup while it is in front
        if (popup != null) main.post(popup);
        if (popup != null && pin != null) return true;
        final boolean[] shown = new boolean[1];
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        main.post(new Runnable() {
            @Override public void run() {
                try { shown[0] = service.pinOsd(pin); } finally { done.countDown(); }
            }
        });
        try { done.await(2, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        return shown[0];
    }
}
