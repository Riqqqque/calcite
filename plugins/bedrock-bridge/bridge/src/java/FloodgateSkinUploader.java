package org.geysermc.geyser.skin;

import org.geysermc.geyser.GeyserImpl;
import org.geysermc.geyser.session.GeyserSession;

/**
 * The embedded build has no global skin service. The pinned Geyser core
 * always constructs this class after loading a valid Floodgate key.
 * The session adapter understands the no-subscriber values below.
 */
public final class FloodgateSkinUploader {
    public FloodgateSkinUploader(GeyserImpl geyser) {
        if (geyser == null) throw new IllegalArgumentException("Missing translator");
    }

    public static void verifyLocalPolicy() {
        if (!FloodgateSkinUploader.class.getProtectionDomain().getCodeSource().getLocation()
                .equals(org.calcite.bedrock.Bootstrap.class.getProtectionDomain().getCodeSource().getLocation())) {
            throw new IllegalStateException("Local skin policy must be bundled with the bridge");
        }
    }

    public FloodgateSkinUploader start() {
        return this;
    }

    public boolean isAllowSubscribers() { return false; }
    public int getId() { return -1; }
    public String getVerifyCode() { return null; }

    public void uploadSkin(GeyserSession session) {
        // JavaLoginFinishedTranslator calls this unconditionally when a
        // handler exists. Never read the client's token or skin here.
    }

    public void close() {
        // No client, worker thread, key material or upload queue is owned.
    }
}
