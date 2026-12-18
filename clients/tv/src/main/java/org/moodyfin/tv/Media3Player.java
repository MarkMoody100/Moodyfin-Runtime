package org.moodyfin.tv;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.view.Gravity;
import android.view.SurfaceView;
import android.widget.FrameLayout;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoSize;
import androidx.media3.common.text.CueGroup;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.ProgressiveMediaSource;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import java.util.Collections;
import java.util.function.Consumer;

/** Only progressive, same-origin HTTP media; no external resolvers or playlist requests. */
@UnstableApi
final class Media3Player implements PlayerPort {
    private final Transport transport;
    private final FrameLayout frame;
    private final SurfaceView surface;
    private final ExoPlayer player;
    private boolean released;
    private boolean transcoded;
    private float aspect;
    private Consumer<String> captionOutput = text -> {};
    private MediaTracks audio = MediaTracks.read(Tracks.EMPTY, Track.AUDIO);
    private MediaTracks captions = MediaTracks.read(Tracks.EMPTY, Track.CAPTIONS);

    static boolean supports(int width, int height) {
        MediaCodecList codecs = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
        MediaFormat video = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        MediaFormat audio = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, 48000, 2);
        return codecs.findDecoderForFormat(video) != null && codecs.findDecoderForFormat(audio) != null;
    }

    Media3Player(FrameLayout frame, Transport transport) {
        this.frame = frame;
        this.transport = transport;
        surface = new SurfaceView(frame.getContext());
        surface.setSecure(true);
        frame.addView(surface, 0);
        frame.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> fit());
        player = new ExoPlayer.Builder(frame.getContext())
                .setAudioAttributes(AudioAttributes.DEFAULT, true)
                .setHandleAudioBecomingNoisy(true).setUsePlatformDiagnostics(false).build();
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build());
        player.setVideoSurfaceView(surface);
    }

    private void fit() {
        int width = frame.getWidth();
        int height = frame.getHeight();
        if (aspect <= 0 || width == 0 || height == 0 || released) return;
        if (width > height * aspect) width = Math.round(height * aspect);
        else height = Math.round(width / aspect);
        if (width != surface.getWidth() || height != surface.getHeight()) {
            surface.setLayoutParams(new FrameLayout.LayoutParams(width, height, Gravity.CENTER));
        }
    }

    @Override public void play(Playback.Selection selection, String token, Events events) {
        transcoded = selection.transcoded() || selection.live();
        OkHttpDataSource.Factory http = new OkHttpDataSource.Factory(transport.media)
                .setDefaultRequestProperties(Collections.singletonMap("Authorization", transport.authorization(token)));
        ProgressiveMediaSource source = new ProgressiveMediaSource.Factory(http)
                .setLoadErrorHandlingPolicy(new DefaultLoadErrorHandlingPolicy(0))
                .createMediaSource(MediaItem.fromUri(transport.url(selection.stream())));
        player.addListener(new Player.Listener() {
            @Override public void onVideoSizeChanged(VideoSize size) {
                if (size.height == 0) return;
                aspect = size.width * size.pixelWidthHeightRatio / size.height;
                fit();
            }
            @Override public void onTracksChanged(Tracks tracks) {
                if (released) return;
                audio = MediaTracks.read(tracks, Track.AUDIO);
                captions = MediaTracks.read(tracks, Track.CAPTIONS);
                if (!tracks.isTypeSelected(C.TRACK_TYPE_TEXT)) captionOutput.accept("");
            }
            @Override public void onCues(CueGroup cues) {
                if (!released && !player.getTrackSelectionParameters().disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) {
                    captionOutput.accept(MediaTracks.text(cues));
                }
            }
            @Override public void onPlaybackStateChanged(int state) {
                if (released) return;
                if (state == Player.STATE_READY) events.ready();
                if (state == Player.STATE_ENDED) events.ended();
            }
            @Override public void onPlayWhenReadyChanged(boolean play, int reason) {
                if (!released) events.changed();
            }
            @Override public void onPositionDiscontinuity(Player.PositionInfo from, Player.PositionInfo to, int reason) {
                if (!released && reason == Player.DISCONTINUITY_REASON_SEEK) events.changed();
            }
            @Override public void onPlayerError(PlaybackException error) {
                if (released) return;
                for (Throwable t = error; t != null; t = t.getCause()) {
                    if (t instanceof HttpDataSource.InvalidResponseCodeException httpError
                            && (httpError.responseCode == 401 || httpError.responseCode == 403)) {
                        events.error(true);
                        return;
                    }
                }
                events.error(false);
            }
        });
        player.setMediaSource(source, selection.positionMs());
        player.prepare();
        player.play();
    }

    @Override public void captions(Consumer<String> output) { captionOutput = output; }
    @Override public String trackLabel(Track type) {
        return (type == Track.AUDIO ? audio : captions).label();
    }
    @Override public void cycle(Track type) {
        if (released) return;
        MediaTracks current = MediaTracks.read(player.getCurrentTracks(), type);
        TrackSelectionParameters next = current.next(player.getTrackSelectionParameters());
        if (type == Track.CAPTIONS) captionOutput.accept("");
        player.setTrackSelectionParameters(next);
    }
    @Override public boolean paused() { return !player.getPlayWhenReady(); }
    @Override public void pause(boolean paused) { player.setPlayWhenReady(!paused); }
    @Override public boolean seekable() { return !transcoded && player.isCurrentMediaItemSeekable() && duration() > 0; }
    @Override public long position() { return Math.max(0, player.getCurrentPosition()); }
    @Override public long duration() { return Math.max(0, player.getDuration()); }
    @Override public void skip(int seconds) {
        if (seekable()) player.seekTo(Math.max(0, Math.min(duration() - 1, position() + seconds * 1000L)));
    }
    @Override public void seekTo(long positionMs) {
        if (!released && seekable() && positionMs > position() && positionMs <= duration()) player.seekTo(positionMs);
    }
    @Override public void release() {
        released = true;
        captionOutput.accept("");
        player.release();
    }
}
