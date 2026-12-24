package cc.iccmc.epass.cast;

final class ProjectionCleanup {
    private ProjectionCleanup() {}

    static void release(Runnable finishSession, Runnable... resources) {
        finishSession.run();
        for (Runnable release : resources) {
            if (release == null) continue;
            try {
                release.run();
            } catch (RuntimeException ignored) {
                // The system may have revoked one resource already.
            }
        }
    }
}
