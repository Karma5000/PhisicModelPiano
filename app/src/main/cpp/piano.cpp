// Pianoforte a sintesi modale: ogni nota = somma di modi di corda.
// Parametri regolabili dal vivo (gP) per tarare il suono a orecchio.
#include <jni.h>
#include <oboe/Oboe.h>
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <memory>
#include <vector>

namespace {
constexpr int kVoices = 32, kMaxModes = 96;
constexpr float kPi = 3.14159265f;
enum { P_VOL, P_BRIGHT, P_SUSTAIN, P_HF, P_INHARM, P_REVERB, P_BODY, P_COUNT };
std::atomic<float> gP[P_COUNT] = {{1.f}, {1.f}, {1.f}, {1.f}, {1.f}, {0.25f}, {0.5f}};
float par(int i) { return gP[i].load(std::memory_order_relaxed); }

struct Mode { float re, im, cr, ci; };

struct Biquad {
    float b0 = 0, b1 = 0, b2 = 0, a1 = 0, a2 = 0, z1 = 0, z2 = 0;
    void bandpass(float f, float q, float sr) {
        float w = 2 * kPi * f / sr, al = std::sin(w) / (2 * q), a0 = 1 + al;
        b0 = al / a0; b1 = 0; b2 = -al / a0; a1 = -2 * std::cos(w) / a0; a2 = (1 - al) / a0;
    }
    float tick(float x) { float y = b0 * x + z1; z1 = b1 * x - a1 * y + z2; z2 = b2 * x - a2 * y; return y; }
};

struct Comb {
    std::vector<float> b; int i = 0; float fb = 0.8f, damp = 0.25f, lp = 0;
    void init(int n) { b.assign(n, 0.f); i = 0; lp = 0; }
    float tick(float x) {
        float y = b[i]; lp = y * (1 - damp) + lp * damp; b[i] = x + lp * fb;
        if (++i >= (int) b.size()) i = 0;
        return y;
    }
};

struct Allpass {
    std::vector<float> b; int i = 0;
    void init(int n) { b.assign(n, 0.f); i = 0; }
    float tick(float x) {
        float d = b[i], y = d - x; b[i] = x + d * 0.5f;
        if (++i >= (int) b.size()) i = 0;
        return y;
    }
};

struct Voice {
    Mode m[kMaxModes]; int n = 0;
    float env = 0, rel = 1.f, noise = 0, noiseLp = 0, atk = 1.f, atkStep = 0.f;
    int note = -1; bool active = false, keyUp = false, releasing = false;
    uint32_t age = 0, rng = 1;

    // modo con fase iniziale seno (corda colpita: spostamento nullo, velocita' iniziale)
    void add(float f, float a, float t60, float sr) {
        if (n >= kMaxModes) return;
        float w = 2 * kPi * f / sr, r = std::exp(-6.9078f / (t60 * sr));
        m[n++] = {0.f, -a, r * std::cos(w), r * std::sin(w)};
    }

    void start(int nt, float vel, float sr, float bright, float sustain, float hf, float inh) {
        note = nt; active = true; keyUp = false; releasing = false; env = 1.f; n = 0;
        float f0   = 440.f * std::pow(2.f, (nt - 69) / 12.f);
        float B    = 1.2e-4f * std::exp(0.05f * (nt - 21)) * inh;
        float t60n = 40.f * std::exp(-0.032f * (nt - 21)) * sustain;
        float fc   = (250.f + 3500.f * vel * vel) * bright;   // feltro: piu' morbido
        float x0   = 0.125f;
        float gain = 0.5f * std::pow(vel, 1.3f);
        float tr   = 0.12f + 0.6f * std::exp(-0.04f * (nt - 21));
        rel = std::exp(-6.9078f / (tr * sr));
        noise = 0.4f * vel * vel; noiseLp = 0.f;
        atk = 0.f; atkStep = 1.f / ((0.002f + 0.004f * (1.f - vel)) * sr);   // attacco 2-6 ms
        for (int k = 1; k <= 60; k++) {
            float fk = k * f0 * std::sqrt(1.f + B * k * k);
            if (fk > 10000.f || fk > 0.45f * sr) break;
            float x2 = (fk / fc) * (fk / fc);
            float a = gain * std::sin(kPi * k * x0) / k / ((1.f + x2) * std::sqrt(1.f + x2));
            float t60 = t60n / (1.f + hf * std::pow(fk / 1500.f, 1.6f));
            if (k <= 12) {
                add(fk, a, std::min(t60, std::max(0.25f, 0.12f * t60)), sr);  // suono immediato
                add(fk * 1.0005f, 0.30f * a, t60, sr);                        // coda: due corde
                add(fk * 0.9995f, 0.30f * a, t60, sr);                        // leggermente scordate
            } else {
                add(fk, a, t60, sr);
            }
        }
    }

    float tick() {
        float s = 0;
        for (int i = 0; i < n; i++) {
            Mode &q = m[i]; s += q.re;
            float nr = q.re * q.cr - q.im * q.ci; q.im = q.re * q.ci + q.im * q.cr; q.re = nr;
        }
        rng = rng * 1664525u + 1013904223u;
        float nz = ((rng >> 8) * (1.f / 8388608.f) - 1.f) * noise;
        noiseLp += 0.03f * (nz - noiseLp); noise *= 0.9990f;   // tonfo grave, non uno scatto
        s += noiseLp;
        if (releasing) { env *= rel; if (env < 1e-4f) active = false; }
        if (atk < 1.f) atk = std::min(1.f, atk + atkStep);
        return s * env * atk;
    }
};

struct Ev { uint8_t s, d1, d2; };

class Piano : public oboe::AudioStreamDataCallback {
public:
    bool start() {
        oboe::AudioStreamBuilder b;
        b.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Exclusive)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(1)
            ->setDataCallback(this);
        if (b.openStream(stream_) != oboe::Result::OK) return false;
        sr_ = (float) stream_->getSampleRate();
        static const float fr[12] = {90, 130, 185, 250, 340, 460, 620, 830, 1100, 1500, 2000, 2700};
        for (int i = 0; i < 12; i++) body_[i].bandpass(fr[i], 4.f, sr_);
        static const int cd[4] = {1116, 1188, 1277, 1356};
        for (int i = 0; i < 4; i++) comb_[i].init((int) (cd[i] * sr_ / 44100.f));
        ap_[0].init((int) (556 * sr_ / 44100.f)); ap_[1].init((int) (441 * sr_ / 44100.f));
        stream_->setBufferSizeInFrames(stream_->getFramesPerBurst() * 2);
        return stream_->requestStart() == oboe::Result::OK;
    }
    void stop() { if (stream_) { stream_->stop(); stream_->close(); stream_.reset(); } }

    void push(int s, int d1, int d2) {
        while (lock_.test_and_set(std::memory_order_acquire)) {}
        uint32_t h = head_.load(std::memory_order_relaxed);
        if (h - tail_.load(std::memory_order_acquire) < 256) {
            q_[h & 255] = {(uint8_t) s, (uint8_t) d1, (uint8_t) d2};
            head_.store(h + 1, std::memory_order_release);
        }
        lock_.clear(std::memory_order_release);
    }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *, void *data, int32_t frames) override {
        uint32_t t = tail_.load(std::memory_order_relaxed);
        while (t != head_.load(std::memory_order_acquire)) { handle(q_[t & 255]); ++t; }
        tail_.store(t, std::memory_order_release);
        float vol = par(P_VOL), rev = par(P_REVERB), bodyMix = par(P_BODY) * 0.15f;
        float *out = static_cast<float *>(data);
        for (int i = 0; i < frames; i++) {
            float s = 0;
            for (auto &v : v_) if (v.active) s += v.tick();
            float b = 0;
            for (auto &f : body_) b += f.tick(s);
            float dry = s + bodyMix * b;
            float r = 0;
            for (auto &c : comb_) r += c.tick(dry);
            r *= 0.25f;
            for (auto &a : ap_) r = a.tick(r);
            out[i] = std::tanh(vol * (dry + rev * r));
        }
        return oboe::DataCallbackResult::Continue;
    }

private:
    void handle(const Ev &e) {
        int t = e.s & 0xF0;
        if (t == 0x90 && e.d2 > 0) {
            Voice *best = &v_[0];
            for (auto &x : v_) { if (!x.active) { best = &x; break; } if (x.age < best->age) best = &x; }
            best->start(e.d1, e.d2 / 127.f, sr_, par(P_BRIGHT), par(P_SUSTAIN), par(P_HF), par(P_INHARM));
            best->age = ++clock_;
        } else if (t == 0x80 || t == 0x90) {
            for (auto &x : v_)
                if (x.active && x.note == e.d1 && !x.keyUp && !x.releasing) {
                    if (pedal_) x.keyUp = true; else x.releasing = true;
                }
        } else if (t == 0xB0) {
            if (e.d1 == 64) {
                bool p = e.d2 >= 64;
                if (!p && pedal_) for (auto &x : v_) if (x.keyUp) { x.keyUp = false; x.releasing = true; }
                pedal_ = p;
            } else if (e.d1 == 120 || e.d1 == 123) {
                for (auto &x : v_) if (x.active) x.releasing = true;
            }
        }
    }

    std::shared_ptr<oboe::AudioStream> stream_;
    Voice v_[kVoices]; Biquad body_[12]; Comb comb_[4]; Allpass ap_[2]; float sr_ = 48000.f;
    Ev q_[256]; std::atomic<uint32_t> head_{0}, tail_{0}; std::atomic_flag lock_ = ATOMIC_FLAG_INIT;
    bool pedal_ = false; uint32_t clock_ = 0;
};

std::unique_ptr<Piano> g;
}  // namespace

extern "C" {
JNIEXPORT jboolean JNICALL Java_com_example_midipiano_Native_start(JNIEnv *, jobject) {
    if (!g) g = std::make_unique<Piano>();
    return g->start();
}
JNIEXPORT void JNICALL Java_com_example_midipiano_Native_stop(JNIEnv *, jobject) { if (g) g->stop(); }
JNIEXPORT void JNICALL Java_com_example_midipiano_Native_midi(JNIEnv *, jobject, jint s, jint a, jint b) {
    if (g) g->push(s, a, b);
}
JNIEXPORT void JNICALL Java_com_example_midipiano_Native_setParam(JNIEnv *, jobject, jint id, jfloat v) {
    if (id >= 0 && id < P_COUNT) gP[id].store(v, std::memory_order_relaxed);
}
}
