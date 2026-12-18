package org.moodyfin.tv;

interface PlayerPort {
    interface Events {
        void ready();
        void changed();
        void ended();
        void error(boolean denied);
    }
    void play(Playback.Selection selection, String token, Events events);
    void pause(boolean paused);
    void skip(int seconds);
    default void seekTo(long positionMs) {}
    enum Track { AUDIO, CAPTIONS }
    default String trackLabel(Track type) { return null; }
    default void cycle(Track type) {}
    default void captions(java.util.function.Consumer<String> output) {}
    boolean seekable();
    boolean paused();
    long position();
    long duration();
    void release();
}
