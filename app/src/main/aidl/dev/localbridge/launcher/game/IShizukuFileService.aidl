package dev.localbridge.launcher.game;

interface IShizukuFileService {
    boolean targetExists() = 1;
    long getTargetSize() = 2;
    String getTargetSha256() = 3;
    byte[] readTargetChunk(long offset, int length) = 4;
    boolean beginWriteTarget() = 5;
    boolean writeTargetChunk(in byte[] data) = 6;
    boolean commitWriteTarget() = 7;
    void abortWriteTarget() = 8;
    int forceStopGame() = 9;
    void destroy() = 16777114;
}
