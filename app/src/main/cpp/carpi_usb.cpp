// CarPi Radio built-in SDR driver (build 48): opens the RTL-SDR dongle with librtlsdr
// from the USB file descriptor Android's UsbManager gives the app, and hands the raw
// IQ bytes (u8 pairs, as rtl_tcp sends them) to Kotlin. Replaces the separate
// "Rtl-sdr driver" app (marto.rtl_tcp_andro) and its TCP link on 127.0.0.1:1234.
//
// Commands use the rtl_tcp numbers, so RadioEngine sends the same codes either way.

#include <jni.h>
#include <android/log.h>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstring>
#include <mutex>
#include <thread>
#include <vector>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <cerrno>

#include "rtl-sdr.h"
// From rtl-sdr-android.h, declared here because that header's extern "C" block is
// never closed (fine for C, breaks C++).
extern "C" {
int rtlsdr_open2(rtlsdr_dev_t** out_dev, int fd, const char* devicePath);
int rtlsdr_is_device_lost(rtlsdr_dev_t* dev);
}

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "CarPiRadio", __VA_ARGS__)
#define JNI(ret, name) extern "C" JNIEXPORT ret JNICALL Java_io_github_carrisma1978_carpiradio_sdr_UsbSdrNative_##name

static std::mutex g_devLock;               // open / close / commands
static rtlsdr_dev_t* g_dev = nullptr;
static std::thread g_reader;

// IQ ring buffer: 8 MB = 2 s at 2.048 MS/s.
static constexpr size_t RING = 8u << 20;
static std::vector<uint8_t> g_ring(RING);
static uint64_t g_head = 0, g_tail = 0;    // bytes written / read (ever)
static std::mutex g_ringLock;
static std::condition_variable g_ringCv;
static bool g_ended = true;                // reader stopped (closed, or dongle lost)
static std::atomic<int64_t> g_dropped{0};  // bytes lost because Kotlin fell behind

static void onSamples(unsigned char* buf, uint32_t len, void*) {
    {
        std::lock_guard<std::mutex> l(g_ringLock);
        if (RING - (size_t)(g_head - g_tail) < len) { g_dropped += len; return; }
        size_t p = (size_t)(g_head % RING), first = std::min<size_t>(len, RING - p);
        std::memcpy(&g_ring[p], buf, first);
        if (first < len) std::memcpy(&g_ring[0], buf + first, len - first);
        g_head += len;
    }
    g_ringCv.notify_one();
}

// Opens the dongle. Returns the tuner type (rtl_tcp numbering: 5 = R820T) or < 0 on error.
JNI(jint, open)(JNIEnv* env, jobject, jint fd, jstring path) {
    std::lock_guard<std::mutex> l(g_devLock);
    if (g_dev) return -100;
    const char* p = env->GetStringUTFChars(path, nullptr);
    rtlsdr_dev_t* dev = nullptr;
    int r = rtlsdr_open2(&dev, fd, p);
    env->ReleaseStringUTFChars(path, p);
    if (r < 0 || !dev) { LOGI("usb sdr: open failed (%d)", r); return r < 0 ? r : -1; }
    rtlsdr_set_sample_rate(dev, 1440000);
    rtlsdr_set_tuner_gain_mode(dev, 0);
    rtlsdr_set_agc_mode(dev, 0);
    rtlsdr_reset_buffer(dev);
    g_dev = dev;
    {
        std::lock_guard<std::mutex> rl(g_ringLock);
        g_head = g_tail = 0; g_ended = false; g_dropped = 0;
    }
    g_reader = std::thread([dev] {
        // 16 buffers of 32 KB: 8 ms each at 2.048 MS/s, so samples arrive steadily.
        int res = rtlsdr_read_async(dev, onSamples, nullptr, 16, 32768);
        LOGI("usb sdr: reading ended (%d)%s", res, rtlsdr_is_device_lost(dev) ? ", dongle lost" : "");
        { std::lock_guard<std::mutex> rl(g_ringLock); g_ended = true; }
        g_ringCv.notify_all();
    });
    int tuner = (int)rtlsdr_get_tuner_type(dev);
    LOGI("usb sdr: opened, tuner type %d", tuner);
    return tuner;
}

// Fills out[0..n) with IQ bytes. Returns n, -1 if the dongle stopped (closed or lost),
// -2 if no samples came for 3 s.
JNI(jint, read)(JNIEnv* env, jobject, jbyteArray out, jint n) {
    std::unique_lock<std::mutex> l(g_ringLock);
    bool ok = g_ringCv.wait_for(l, std::chrono::seconds(3),
                                [n] { return g_ended || g_head - g_tail >= (uint64_t)n; });
    if (g_head - g_tail < (uint64_t)n) return (g_ended || !ok) ? (g_ended ? -1 : -2) : -2;
    size_t p = (size_t)(g_tail % RING), first = std::min<size_t>((size_t)n, RING - p);
    env->SetByteArrayRegion(out, 0, (jsize)first, (const jbyte*)&g_ring[p]);
    if (first < (size_t)n) env->SetByteArrayRegion(out, (jsize)first, (jsize)(n - first), (const jbyte*)&g_ring[0]);
    g_tail += n;
    return n;
}

// rtl_tcp command codes: 1 frequency, 2 sample rate, 3 gain mode, 4 gain (0.1 dB),
// 5 ppm, 8 RTL AGC, 0x0e bias-T. Returns librtlsdr's result (0 = OK).
JNI(jint, command)(JNIEnv*, jobject, jint cmd, jint value) {
    std::lock_guard<std::mutex> l(g_devLock);
    if (!g_dev) return -1;
    switch (cmd) {
        case 0x01: return rtlsdr_set_center_freq(g_dev, (uint32_t)value);
        case 0x02: return rtlsdr_set_sample_rate(g_dev, (uint32_t)value);
        case 0x03: return rtlsdr_set_tuner_gain_mode(g_dev, value);
        case 0x04: return rtlsdr_set_tuner_gain(g_dev, value);
        case 0x05: return rtlsdr_set_freq_correction(g_dev, value);
        case 0x08: return rtlsdr_set_agc_mode(g_dev, value);
        case 0x0e: return rtlsdr_set_bias_tee(g_dev, value);
        default: return -2;
    }
}

// Stops reading and releases the dongle (safe to call twice).
JNI(void, close)(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> l(g_devLock);
    if (!g_dev) return;
    rtlsdr_cancel_async(g_dev);
    if (g_reader.joinable()) g_reader.join();
    rtlsdr_close(g_dev);
    g_dev = nullptr;
    { std::lock_guard<std::mutex> rl(g_ringLock); g_ended = true; }
    g_ringCv.notify_all();
    LOGI("usb sdr: closed");
}

// Build 50: true once any samples have arrived since open, waiting up to ms.
// A "stuck" dongle (left streaming when an app was killed) opens and answers commands
// but never sends samples.
JNI(jboolean, waitSamples)(JNIEnv*, jobject, jint ms) {
    std::unique_lock<std::mutex> l(g_ringLock);
    g_ringCv.wait_for(l, std::chrono::milliseconds(ms), [] { return g_ended || g_head > 0; });
    return g_head > 0;
}

// Build 50: USB port reset on the UsbManager file descriptor (call with the dongle
// closed). Returns 0 or -errno.
JNI(jint, resetPort)(JNIEnv*, jobject, jint fd) {
    int r = ioctl(fd, USBDEVFS_RESET, 0);
    int e = r < 0 ? errno : 0;
    LOGI("usb sdr: port reset %s", r < 0 ? strerror(e) : "ok");
    return r < 0 ? -e : 0;
}

// Log only: IQ bytes dropped because the app fell behind.
JNI(jlong, dropped)(JNIEnv*, jobject) { return g_dropped.load(); }
