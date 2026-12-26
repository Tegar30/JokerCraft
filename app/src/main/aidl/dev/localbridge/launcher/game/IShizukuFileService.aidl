package dev.localbridge.launcher.game;

interface IShizukuFileService {
    boolean targetExists(String path) = 1;
    long getTargetSize(String path) = 2;
    String getTargetSha256(String path) = 3;
    byte[] readTargetChunk(String path, long offset, int length) = 4;
    boolean beginWriteTarget(String path) = 5;
    boolean writeTargetChunk(in byte[] data) = 6;
    boolean commitWriteTarget() = 7;
    void abortWriteTarget() = 8;
    int forceStopGame(String packageName) = 9;
    byte[] listRelativeFilesGzip(String rootDir) = 10;
    String readRecentCrashLogcat(int maxBytes) = 11;
    void destroy() = 16777114;
}
