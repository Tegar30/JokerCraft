package dev.localbridge.launcher.game;

interface IShizukuFileService {
    boolean targetExists();
    long getTargetSize();
    String getTargetSha256();
    byte[] readTargetChunk(long offset, int length);
    boolean beginWriteTarget();
    boolean writeTargetChunk(in byte[] data);
    boolean commitWriteTarget();
    void abortWriteTarget();
    int forceStopGame();
    void destroy() = 16777114;
}
