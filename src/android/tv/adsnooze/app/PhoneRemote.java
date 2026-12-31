package tv.adsnooze.app;

import android.content.Context;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Serializes starts and stops off the UI thread, including rapid dashboard toggles. */
final class PhoneRemote {
    private final Context ctx;
    private final LanRemoteServer.Backend backend;
    private final ExecutorService control = Executors.newSingleThreadExecutor();
    private volatile RelayRemoteClient relay;
    private volatile LanRemoteServer local;

    PhoneRemote(Context ctx, LanRemoteServer.Backend backend) {
        this.ctx = ctx;
        this.backend = backend;
    }

    boolean running() {
        RelayRemoteClient cloud = relay;
        LanRemoteServer lan = local;
        return (cloud != null && cloud.isConnected()) || (lan != null && lan.isRunning());
    }

    RelayRemoteClient.Pairing pairing() {
        RelayRemoteClient cloud = relay;
        return cloud == null ? null : cloud.pairing();
    }

    void requestPairCode() {
        RelayRemoteClient cloud = relay;
        if (cloud != null && cloud.isConnected()) control.execute(cloud::requestPairCode);
    }

    void reconnectNow() {
        RelayRemoteClient cloud = relay;
        if (cloud != null) cloud.reconnectNow();
    }

    String lanUrl() {
        LanRemoteServer lan = local;
        return lan != null && lan.isRunning() ? lan.pairingUrl() : null;
    }

    void resetPairing() {
        control.execute(() -> {
            stop();
            if (Store.saveRelayPairing(ctx, null, null)) backend.log("Phone pairing reset");
            startLocked();
        });
    }

    void sync() {
        control.execute(() -> {
            stop();
            startLocked();
        });
    }

    private void startLocked() {
        if (!Store.lanRemoteEnabled(ctx)) return;
        String host = Store.string(ctx, "relay_host", RelayRemoteClient.DEFAULT_HOST);
        if (RelayRemoteClient.validHost(host)) {
            relay = new RelayRemoteClient(host, RelayRemoteClient.DEFAULT_PORT, RelayRemoteClient.DEFAULT_PATH,
                    Store.relayToken(ctx), Store.relaySecret(ctx), (token, secret) -> {
                        if (!Store.saveRelayPairing(ctx, token, secret)) backend.log("Could not save phone pairing");
                    }, backend);
            relay.start();
        } else if (!"off".equalsIgnoreCase(host)) {
            backend.log("Invalid relay_host, HTTPS remote disabled");
        }
        if (Store.intValue(ctx, "lan_local", 1) == 1) {
            RelayRemoteClient cloud = relay;
            LanRemoteServer server = new LanRemoteServer(LanRemoteServer.PORT, backend, report -> {
                if (cloud != null) cloud.sendLanFlag(report);
            });
            if (server.start()) local = server;
        }
    }

    void close() {
        control.execute(this::stop);
        control.shutdown();
    }

    private void stop() {
        if (local != null) local.stop();
        if (relay != null) relay.stop();
        local = null;
        relay = null;
    }
}
