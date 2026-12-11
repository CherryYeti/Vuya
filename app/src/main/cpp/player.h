#pragma once

#include <jni.h>

#include <atomic>
#include <condition_variable>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "audio_out.h"
#include "smb_io.h"

struct AVCodecContext;
struct AVFormatContext;
struct AVFrame;
struct AVPacket;
struct AVStream;
struct ANativeWindow;
struct SwsContext;

// Bounded FIFO of demuxed packets. Flush() bumps the serial so decoders know to reset.
class PacketQueue {
public:
    ~PacketQueue();
    void Put(AVPacket *packet);  // takes ownership; an empty packet marks end of stream
    AVPacket *Get(int *serial);  // blocks; nullptr once aborted
    void Flush();
    void Abort();
    int Serial();
    size_t Bytes();
    size_t Count();

private:
    std::mutex mutex_;
    std::condition_variable cv_;
    std::deque<AVPacket *> packets_;
    size_t bytes_ = 0;
    int serial_ = 0;
    bool aborted_ = false;
};

// Plays one media source with FFmpeg: demux + decode threads, video rendered into an Android
// Surface (MediaCodec when possible, otherwise software decode), audio through AudioOut.
class Player {
public:
    enum State { STATE_OPENING = 0, STATE_PLAYING = 1, STATE_ENDED = 2, STATE_ERROR = 3 };

    // A subtitle file found next to the video (SRT, ASS, WebVTT, …), already read into memory.
    struct ExternalSubtitle {
        std::string name;
        std::string data;  // UTF-8
    };
    // A picture subtitle (PGS, VobSub, DVB): the visible part of the subtitle canvas, ARGB.
    struct SubtitleImage {
        int width = 0, height = 0;
        int canvasWidth = 0;  // width of the frame the subtitle was authored for
        std::vector<uint32_t> pixels;
    };
    struct Subtitle {
        std::string text;
        std::shared_ptr<const SubtitleImage> image;  // shown instead of text when set
    };

    // `surface` and `smbSource` are global refs owned by the player (smbSource may be null, in
    // which case `url` is opened directly by FFmpeg). `nameHint` is the layout guessed from the
    // file name, or -1 if the name says nothing. External subtitles are listed after the
    // embedded tracks; the first one is turned on.
    Player(JavaVM *vm, jobject surface, std::string url, jobject smbSource, int nameHint,
           std::vector<ExternalSubtitle> externalSubtitles);
    ~Player();

    void Start();
    // Stops playback without blocking the caller; the player deletes itself once threads finish.
    static void Release(Player *player);

    void SetPaused(bool paused);
    bool Paused() const { return paused_; }
    void Seek(double seconds);
    double Position() const;
    double Duration() const { return duration_; }
    State GetState() const { return state_; }
    // Why the player is in STATE_ERROR, for the user (empty otherwise).
    std::string ErrorMessage();
    // A problem that does not stop playback (no sound, subtitles that cannot be shown, slow
    // software decoding), once: returns "" when there is nothing new.
    std::string TakeNotice();
    // The network source stopped answering; the player keeps trying to continue where it was.
    bool Reconnecting() const { return reconnecting_; }
    // Automatic layout, or -1 until the stream is open: stream metadata, then the name hint, then
    // a guess from the frame shape.
    int DetectedMode() const { return detectedMode_; }
    float DisplayAspect() const { return displayAspect_; }
    // True once a video frame has been sent to the surface.
    bool HasPresented() const { return presented_; }

    // Audio and (text) subtitle tracks, available once the stream is open (empty before).
    std::vector<std::string> AudioTrackLabels() const;
    std::vector<std::string> SubtitleTrackLabels() const;
    int AudioTrack() const { return audioTrack_; }         // index into AudioTrackLabels, or -1
    int SubtitleTrack() const { return subtitleTrack_; }   // index into SubtitleTrackLabels, or -1 (off)
    // Switch tracks; applied by the demux thread, which then re-seeks to the current position.
    void SelectAudioTrack(int index) { audioRequest_ = index; }
    void SelectSubtitleTrack(int index) { subtitleRequest_ = index; }  // -1 turns subtitles off
    // Subtitle to show at the current video position (empty when none).
    Subtitle CurrentSubtitle();

    // Playback speed (pitch is kept), and how much later than the picture the sound plays
    // (seconds; negative plays it earlier).
    void SetSpeed(double speed);
    void SetAudioDelay(double seconds) { audioDelay_ = seconds; }
    // Head rotation for ambisonic soundtracks; see AudioOut::SetRotation.
    void SetListenerRotation(const float rotation[9]);

private:
    void Fail(const std::string &message);
    void Notify(const std::string &message);
    std::string VideoDescription() const;
    void NotifySoftwareDecoding();
    void DemuxThread();
    bool Open(JNIEnv *env);
    bool OpenVideoDecoder(bool hardware);
    AVCodecContext *OpenDecoder(AVStream *stream);
    bool OpenAudioDecoder();
    void ListTracks();
    void SwitchAudioTrack(int index);
    void SwitchSubtitleTrack(int index);
    void DecodeSubtitle(AVPacket *packet);
    void LoadExternalSubtitles();
    void RequestSeekToCurrent();
    void VideoThread();
    void AudioThread();
    void DecodeVideoPacket(AVPacket *packet, int serial, JNIEnv *env);
    void PresentVideoFrame(AVFrame *frame, int serial, JNIEnv *env);
    void DrawSoftwareFrame(AVFrame *frame, JNIEnv *env);
    double MasterClock();
    void ResetWallClock(double pts);
    int DetectMode(AVStream *stream) const;
    void Shutdown();

    static int InterruptCallback(void *opaque);

    JavaVM *vm_;
    jobject surface_;
    std::string url_;
    jobject smbSource_;
    int nameHint_;
    std::vector<ExternalSubtitle> externalSubtitles_;

    std::thread demuxThread_;
    std::thread videoThread_;
    std::thread audioThread_;
    std::atomic<bool> abort_{false};
    std::atomic<bool> paused_{false};
    std::atomic<State> state_{STATE_OPENING};
    std::atomic<int> detectedMode_{-1};
    std::atomic<float> displayAspect_{16.0f / 9.0f};
    std::atomic<double> lastPts_{0};
    std::atomic<double> seekTarget_{0};
    std::atomic<bool> seekRequested_{false};
    std::atomic<bool> videoDone_{false};
    std::atomic<bool> audioDone_{false};
    std::atomic<bool> presented_{false};
    std::atomic<bool> audioReady_{false};  // audio_ set up; it may be used from other threads
    std::atomic<bool> reconnecting_{false};
    bool network_ = false;  // read over the network (HTTP, SMB, NFS), so failures may be temporary
    std::atomic<double> speed_{1};
    std::atomic<double> audioDelay_{0};
    double duration_ = 0;
    double startTime_ = 0;

    AVFormatContext *format_ = nullptr;
    int videoIndex_ = -1;
    std::atomic<int> audioIndex_{-1};
    AVCodecContext *videoCodec_ = nullptr;
    AVCodecContext *audioCodec_ = nullptr;

    // Tracks: lists are written once in Open() before tracksReady_ and then only read.
    struct Track {
        int stream;  // -1 for an external subtitle file
        std::string label;
        int external = -1;  // index into externalCues_
    };
    static constexpr int kNoRequest = -100;
    std::vector<Track> audioTracks_;
    std::vector<Track> subtitleTracks_;
    std::atomic<bool> tracksReady_{false};
    std::atomic<int> audioTrack_{-1};
    std::atomic<int> subtitleTrack_{-1};
    std::atomic<int> audioRequest_{kNoRequest};
    std::atomic<int> subtitleRequest_{kNoRequest};
    // A new audio decoder handed from the demux thread to the audio thread on a track switch.
    std::mutex audioSwitchMutex_;
    AVCodecContext *pendingAudioCodec_ = nullptr;

    // Subtitles are decoded on the demux thread into timed cues.
    struct Cue {
        double start, end;
        std::string text;
        std::shared_ptr<const SubtitleImage> image;
    };
    // One decoded event; `empty` events clear what is showing.
    bool DecodeCue(AVCodecContext *codec, AVStream *stream, AVPacket *packet, Cue *cue, bool *empty);
    int subtitleIndex_ = -1;
    // External subtitle cues, start times relative to the start of the video, sorted. Written in
    // Open() before tracksReady_.
    std::vector<std::vector<Cue>> externalCues_;
    std::atomic<int> externalTrack_{-1};
    AVCodecContext *subtitleCodec_ = nullptr;
    std::mutex cuesMutex_;
    std::deque<Cue> cues_;
    bool hardware_ = false;
    int framesDecoded_ = 0;
    int decodeErrors_ = 0;  // in a row, before the first frame
    std::mutex messageMutex_;
    std::string error_, notice_;
    PacketQueue videoQueue_;
    PacketQueue audioQueue_;
    std::unique_ptr<AudioOut> audio_;

    // Wall clock used when there is no (more) audio.
    std::mutex clockMutex_;
    double wallPts_ = -1;
    double wallTime_ = 0;
    double lastRenderTime_ = 0;

    // Software video path.
    ANativeWindow *window_ = nullptr;
    SwsContext *sws_ = nullptr;
    int windowWidth_ = 0;
    int windowHeight_ = 0;

    SmbIo smbIo_;  // used only on the demux thread
};
