package com.termux.terminal;

import java.nio.charset.StandardCharsets;

/**
 * A terminal emulator fed by a remote pseudo-terminal: output arrives through {@link #append(byte[], int)},
 * keystrokes and size changes leave through {@link Transport}. All calls happen on the main thread.
 */
public final class TerminalSession extends TerminalOutput {

    /** Where the session's input and size go. */
    public interface Transport {
        void write(byte[] data, int offset, int count);

        void resize(int columns, int rows);
    }

    TerminalEmulator mEmulator;

    /** Buffer to write translate code points into utf8 before writing to the transport. */
    private final byte[] mUtf8InputBuffer = new byte[5];

    TerminalSessionClient mClient;

    private final Transport mTransport;
    private final Integer mTranscriptRows;
    private boolean mRunning = true;
    /** Output that arrived before the view's first size started the emulator. */
    private java.io.ByteArrayOutputStream mPending = new java.io.ByteArrayOutputStream();

    public TerminalSession(Integer transcriptRows, TerminalSessionClient client, Transport transport) {
        this.mTranscriptRows = transcriptRows;
        this.mClient = client;
        this.mTransport = transport;
    }

    public void updateTerminalSessionClient(TerminalSessionClient client) {
        mClient = client;
        if (mEmulator != null) mEmulator.updateTerminalSessionClient(client);
    }

    /** Tells the remote terminal the new size and reflows or starts the emulator. */
    public void updateSize(int columns, int rows, int cellWidthPixels, int cellHeightPixels) {
        if (mEmulator == null) {
            mEmulator = new TerminalEmulator(this, columns, rows, cellWidthPixels, cellHeightPixels, mTranscriptRows, mClient);
            byte[] pending = mPending.toByteArray();
            mPending = null;
            if (pending.length > 0) append(pending, pending.length);
        } else {
            mEmulator.resize(columns, rows, cellWidthPixels, cellHeightPixels);
        }
        mTransport.resize(columns, rows);
    }

    /** Output from the remote terminal. */
    public void append(byte[] data, int length) {
        if (mEmulator == null) {
            mPending.write(data, 0, length);
            return;
        }
        mEmulator.append(data, length);
        notifyScreenUpdate();
    }

    /** The remote terminal ended: shows [message] and stops sending input. */
    public void finish(String message) {
        if (!mRunning) return;
        mRunning = false;
        if (message != null && mEmulator != null) {
            byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
            mEmulator.append(bytes, bytes.length);
            notifyScreenUpdate();
        }
        mClient.onSessionFinished(this);
    }

    public String getTitle() {
        return (mEmulator == null) ? null : mEmulator.getTitle();
    }

    @Override
    public void write(byte[] data, int offset, int count) {
        if (mRunning) mTransport.write(data, offset, count);
    }

    /** Write the Unicode code point to the terminal encoded in UTF-8. */
    public void writeCodePoint(boolean prependEscape, int codePoint) {
        if (codePoint > 1114111 || (codePoint >= 0xD800 && codePoint <= 0xDFFF)) {
            throw new IllegalArgumentException("Invalid code point: " + codePoint);
        }

        int bufferPosition = 0;
        if (prependEscape) mUtf8InputBuffer[bufferPosition++] = 27;

        if (codePoint <= 0b1111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) codePoint;
        } else if (codePoint <= 0b11111111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11000000 | (codePoint >> 6));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else if (codePoint <= 0b1111111111111111) {
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11100000 | (codePoint >> 12));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        } else {
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b11110000 | (codePoint >> 18));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 12) & 0b111111));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | ((codePoint >> 6) & 0b111111));
            mUtf8InputBuffer[bufferPosition++] = (byte) (0b10000000 | (codePoint & 0b111111));
        }
        write(mUtf8InputBuffer, 0, bufferPosition);
    }

    public TerminalEmulator getEmulator() {
        return mEmulator;
    }

    protected void notifyScreenUpdate() {
        mClient.onTextChanged(this);
    }

    public void reset() {
        mEmulator.reset();
        notifyScreenUpdate();
    }

    public boolean isRunning() {
        return mRunning;
    }

    @Override
    public void titleChanged(String oldTitle, String newTitle) {
        mClient.onTitleChanged(this);
    }

    @Override
    public void onCopyTextToClipboard(String text) {
        mClient.onCopyTextToClipboard(this, text);
    }

    @Override
    public void onPasteTextFromClipboard() {
        mClient.onPasteTextFromClipboard(this);
    }

    @Override
    public void onBell() {
        mClient.onBell(this);
    }

    @Override
    public void onColorsChanged() {
        mClient.onColorsChanged(this);
    }
}
