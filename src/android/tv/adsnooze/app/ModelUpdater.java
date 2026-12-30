package tv.adsnooze.app;

import android.content.Context;
import java.io.IOException;

/** Runs only on the update executor. Never interrupts the current detector session. */
final class ModelUpdater {
    static void apply(Context ctx, UpdateManifest.Models models, long app, UpdateIO io) throws IOException {
        if (app < models.minApp) return;
        io.check();
        if (!Models.install(ctx)) throw new IOException("No working model installation");
        ModelFiles.Slot current = Models.active(ctx);
        if (!models.available(current.version, app)) return;
        Store.log(ctx, "Checking model " + models.version);
        ModelFiles.update(ctx.getFilesDir(), models, current, Models.previous(ctx), io, Models::probe,
                (next, old) -> Models.publish(ctx, next, old));
        Store.log(ctx, "Verified model " + models.version + " ready for next detector load");
    }
}
