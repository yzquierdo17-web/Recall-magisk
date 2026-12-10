package io.github.yzquierdo17.recall;

// Runs inside a Shizuku user service (as the shell user), which is allowed
// to capture the VOICE_CALL audio source.
interface IRecorderService {
    // Shizuku calls this transaction code to tear the service down.
    void destroy() = 16777114;

    // Starts recording into fd. Returns null on success, or an error message.
    String start(in ParcelFileDescriptor fd) = 1;

    // Stops recording and returns the duration in milliseconds.
    long stop() = 2;

    // Error or warning from the last recording, or null.
    String lastError() = 3;

    // Runs a shell command as the shell user and returns its output.
    String exec(String command) = 4;
}
