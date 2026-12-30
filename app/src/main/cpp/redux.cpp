// CPU inference for d-s-b/cohere-nano-redux-1.58bit (CNRD v1).
// Rows are frames or tokens. All activations except the matmul inputs are float.
#include "redux.h"
#include <algorithm>
#include <arm_neon.h>
#include <atomic>
#include <chrono>
#include <cmath>
#include <complex>
#include <condition_variable>
#include <cstring>
#include <fcntl.h>
#include <mutex>
#include <stdexcept>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <thread>
#include <type_traits>
#include <unistd.h>
#include <unordered_map>

namespace redux {
namespace {
using namespace std;
using Vec = vector<float>;
constexpr size_t bytes = 175184448;
constexpr float eps = 2.44140625e-10f;
void require(bool ok) {
    if (!ok) {
        throw runtime_error("Invalid Cohere Nano Redux model or tensor shape.");
    }
}

struct Mapping {
    const uint8_t *data;
    Mapping(const char *path) {
        int fd = ::open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            throw runtime_error("Cannot open Cohere Nano Redux.");
        }
        struct stat st{};
        void *p = MAP_FAILED;
        if (!fstat(fd, &st) && st.st_size == bytes) {
            p = mmap(nullptr, bytes, PROT_READ, MAP_PRIVATE, fd, 0);
        }
        ::close(fd);
        require(p != MAP_FAILED);
        data = static_cast<const uint8_t *>(p);
    }
    Mapping(const Mapping &) = delete;
    ~Mapping() {
        munmap(const_cast<uint8_t *>(data), bytes);
    }
};

struct Entry {
    char name[64];
    uint32_t type, rank, dim[4];
    uint64_t offset, size, scale, scaleBytes;
};
static_assert(sizeof(Entry) == 120);

// Keep the workers alive across chunks; spin briefly between dispatches and park when idle.
class Workers {
    static constexpr auto kSpinWindow = std::chrono::microseconds(400);
    static constexpr int kSpinCheckInterval = 1024;
    static constexpr int kFastSpins = 4096;
    static constexpr int kWaitYieldSpins = 262144;

    using RangeFn = void (*)(void *, int, int);

    struct Dispatch {
        RangeFn fn = nullptr;
        void *ctx = nullptr;
        int n = 0;
        int count = 1;
    };

    struct alignas(64) WorkerSlot {
        std::atomic<uint64_t> done{0};
    };

    // Pack generation with dispatch metadata so all workers observe both in one cache line.
    alignas(64) std::atomic<uint64_t> generation{0};
    Dispatch current{};
    WorkerSlot slots[3];
    alignas(64) std::atomic<int> parked{0};
    mutex parkMu;
    condition_variable parkCv;
    vector<thread> threads;

    static inline void cpuYield() {
#if defined(__aarch64__) || defined(__arm__)
        asm volatile("yield" ::: "memory");
#else
        std::this_thread::yield();
#endif
    }

    template <class F> static void invokeRange(void *ctx, int a, int b) {
        (*static_cast<F *>(ctx))(a, b);
    }

    void runSlice(int id) const {
        const Dispatch d = current;
        int a = int((int64_t(d.n) * id) / d.count);
        int b = int((int64_t(d.n) * (id + 1)) / d.count);
        if (a < b) {
            d.fn(d.ctx, a, b);
        }
    }

    void worker(int id) {
        uint64_t seen = 0;
        auto &myDone = slots[id - 1].done;
        for (;;) {
            uint64_t g = generation.load(std::memory_order_acquire);
            if (g == seen) {
                for (int fast = 0; fast < kFastSpins && g == seen; ++fast) {
                    cpuYield();
                    g = generation.load(std::memory_order_acquire);
                }
            }
            if (g == seen) {
                auto spinStart = std::chrono::steady_clock::now();
                int spins = 0;
                while ((g = generation.load(std::memory_order_acquire)) == seen) {
                    cpuYield();
                    if (++spins == kSpinCheckInterval) {
                        spins = 0;
                        if (std::chrono::steady_clock::now() - spinStart >= kSpinWindow) {
                            break;
                        }
                    }
                }
            }
            if (g == seen) {
                unique_lock<mutex> lock(parkMu);
                parked.fetch_add(1, std::memory_order_seq_cst);
                parkCv.wait(lock, [&] {
                    g = generation.load(std::memory_order_seq_cst);
                    return g != seen;
                });
                parked.fetch_sub(1, std::memory_order_acq_rel);
            }
            if (g & 1ULL) {
                return;
            }
            seen = g;
            runSlice(id);
            myDone.store(seen, std::memory_order_release);
        }
    }

  public:
    Workers() {
        threads.reserve(3);
        for (int i = 1; i <= 3; ++i) {
            try {
                threads.emplace_back([this, i] { worker(i); });
            } catch (const system_error &) {
                break;
            }
        }
    }
    Workers(const Workers &) = delete;
    Workers &operator=(const Workers &) = delete;
    ~Workers() {
        {
            lock_guard<mutex> lock(parkMu);
            generation.fetch_or(1ULL, std::memory_order_seq_cst);
        }
        parkCv.notify_all();
        for (auto &t : threads) {
            t.join();
        }
    }
    template <class F> void parallel(int n, F &&f) {
        if (n <= 0) {
            return;
        }
        int nw = int(threads.size());
        int count = nw + 1;
        if (count == 1 || n == 1) {
            f(0, n);
            return;
        }
        using Fn = std::remove_reference_t<F>;
        current = Dispatch{&invokeRange<Fn>, static_cast<void *>(&f), n, count};
        uint64_t nextGen = generation.load(std::memory_order_relaxed) + 2ULL;
        generation.store(nextGen, std::memory_order_seq_cst);
        if (parked.load(std::memory_order_seq_cst) > 0) {
            lock_guard<mutex> lock(parkMu);
            parkCv.notify_all();
        }
        runSlice(0);
        for (int i = 0; i < nw; ++i) {
            int waitSpins = 0;
            while (slots[i].done.load(std::memory_order_acquire) != nextGen) {
                if (++waitSpins < kWaitYieldSpins) {
                    cpuYield();
                } else {
                    std::this_thread::yield();
                    waitSpins = 0;
                }
            }
        }
    }
};

inline float dot(const float *a, const float *b, int n) {
    float32x4_t s = vdupq_n_f32(0);
    int i = 0;
    for (; i + 4 <= n; i += 4) {
        s = vfmaq_f32(s, vld1q_f32(a + i), vld1q_f32(b + i));
    }
    float sum = vaddvq_f32(s);
    for (; i < n; ++i) {
        sum += a[i] * b[i];
    }
    return sum;
}

// Fast ARM64 NEON exp(x) using Cody-Waite range reduction and a degree-5 polynomial.
// Max relative error < 3e-7 over [-87.3, 88.3]; underflows cleanly to 0 below -87.3365f.
inline float32x4_t vexp_f32(float32x4_t x) {
    const float32x4_t lo = vdupq_n_f32(-87.33654475f);
    const float32x4_t hi = vdupq_n_f32(88.37626266f);
    const float32x4_t log2e = vdupq_n_f32(1.44269504088896341f);
    const float32x4_t ln2_hi = vdupq_n_f32(0.693145751953125f);
    const float32x4_t ln2_lo = vdupq_n_f32(1.42860676533018705e-6f);
    const float32x4_t c5 = vdupq_n_f32(1.3879504e-3f);
    const float32x4_t c4 = vdupq_n_f32(8.3334519e-3f);
    const float32x4_t c3 = vdupq_n_f32(4.1665796e-2f);
    const float32x4_t c2 = vdupq_n_f32(1.6666665e-1f);
    const float32x4_t c1 = vdupq_n_f32(5.0000000e-1f);
    const float32x4_t one = vdupq_n_f32(1.0f);

    float32x4_t xc = vminq_f32(vmaxq_f32(x, lo), hi);
    float32x4_t n = vrndnq_f32(vmulq_f32(xc, log2e));
    float32x4_t r = vfmsq_f32(xc, n, ln2_hi);
    r = vfmsq_f32(r, n, ln2_lo);

    float32x4_t p = vfmaq_f32(c4, c5, r);
    p = vfmaq_f32(c3, p, r);
    p = vfmaq_f32(c2, p, r);
    p = vfmaq_f32(c1, p, r);
    float32x4_t r2 = vmulq_f32(r, r);
    p = vfmaq_f32(vaddq_f32(one, r), p, r2);

    int32x4_t ni = vaddq_s32(vcvtq_s32_f32(n), vdupq_n_s32(127));
    float32x4_t scale = vreinterpretq_f32_s32(vshlq_n_s32(ni, 23));
    float32x4_t out = vmulq_f32(p, scale);
    return vbslq_f32(vcltq_f32(x, lo), vdupq_n_f32(0.0f), out);
}

inline float32x4_t vsigmoid_f32(float32x4_t x) {
    const float32x4_t one = vdupq_n_f32(1.0f);
    float32x4_t nx = vnegq_f32(x);
    float32x4_t e = vexp_f32(nx);
    float32x4_t sig = vdivq_f32(one, vaddq_f32(one, e));
    return vbslq_f32(vcltq_f32(x, vdupq_n_f32(-87.33654475f)), vdupq_n_f32(0.0f), sig);
}

inline float32x4_t vsilu_f32(float32x4_t x) {
    float32x4_t prod = vmulq_f32(x, vsigmoid_f32(x));
    return vbslq_f32(vcltq_f32(x, vdupq_n_f32(-87.33654475f)), vdupq_n_f32(0.0f), prod);
}

inline float silu(float x) {
    return x / (1.f + expf(-x));
}

void residual(Vec &x, const Vec &y, float scale = 1) {
    require(x.size() == y.size());
    size_t n = x.size(), i = 0;
    float32x4_t vs = vdupq_n_f32(scale);
    for (; i + 16 <= n; i += 16) {
        vst1q_f32(x.data() + i + 0, vfmaq_f32(vld1q_f32(x.data() + i + 0), vs, vld1q_f32(y.data() + i + 0)));
        vst1q_f32(x.data() + i + 4, vfmaq_f32(vld1q_f32(x.data() + i + 4), vs, vld1q_f32(y.data() + i + 4)));
        vst1q_f32(x.data() + i + 8, vfmaq_f32(vld1q_f32(x.data() + i + 8), vs, vld1q_f32(y.data() + i + 8)));
        vst1q_f32(x.data() + i + 12, vfmaq_f32(vld1q_f32(x.data() + i + 12), vs, vld1q_f32(y.data() + i + 12)));
    }
    for (; i + 4 <= n; i += 4) {
        vst1q_f32(x.data() + i, vfmaq_f32(vld1q_f32(x.data() + i), vs, vld1q_f32(y.data() + i)));
    }
    for (; i < n; ++i) {
        x[i] += scale * y[i];
    }
}

// Each group of 128 weights is packed low bits first. Arrange the input
// once in the same lane order so packed weights can stay in registers.
struct Group {
    int8x16_t lane[8];
    float scale;
    int32_t sum;
    void quantize(const float *x, bool ternary) {
        float32x4_t p0 = vdupq_n_f32(1e-10f);
        float32x4_t p1 = p0, p2 = p0, p3 = p0;
        for (int i = 0; i < 128; i += 16) {
            p0 = vmaxq_f32(p0, vabsq_f32(vld1q_f32(x + i + 0)));
            p1 = vmaxq_f32(p1, vabsq_f32(vld1q_f32(x + i + 4)));
            p2 = vmaxq_f32(p2, vabsq_f32(vld1q_f32(x + i + 8)));
            p3 = vmaxq_f32(p3, vabsq_f32(vld1q_f32(x + i + 12)));
        }
        float peak = vmaxvq_f32(vmaxq_f32(vmaxq_f32(p0, p1), vmaxq_f32(p2, p3)));
        scale = peak / 127.0f;
        float32x4_t vscale = vdupq_n_f32(scale);
        int8_t q[128];
        int32x4_t vsum = vdupq_n_s32(0);
        int8x16_t ones = vdupq_n_s8(1);
        for (int i = 0; i < 128; i += 16) {
            int32x4_t q0 = vcvtaq_s32_f32(vdivq_f32(vld1q_f32(x + i + 0), vscale));
            int32x4_t q1 = vcvtaq_s32_f32(vdivq_f32(vld1q_f32(x + i + 4), vscale));
            int32x4_t q2 = vcvtaq_s32_f32(vdivq_f32(vld1q_f32(x + i + 8), vscale));
            int32x4_t q3 = vcvtaq_s32_f32(vdivq_f32(vld1q_f32(x + i + 12), vscale));
            int16x8_t s0 = vcombine_s16(vqmovn_s32(q0), vqmovn_s32(q1));
            int16x8_t s1 = vcombine_s16(vqmovn_s32(q2), vqmovn_s32(q3));
            int8x16_t qv = vcombine_s8(vqmovn_s16(s0), vqmovn_s16(s1));
            vst1q_s8(q + i, qv);
            vsum = vdotq_s32(vsum, qv, ones);
        }
        sum = vaddvq_s32(vsum);
        if (ternary) {
            for (int i = 0; i < 2; i++) {
                auto v = vld4q_s8(q + i * 64);
                for (int j = 0; j < 4; j++) {
                    lane[i * 4 + j] = v.val[j];
                }
            }
        } else {
            for (int i = 0; i < 4; i++) {
                auto v = vld2q_s8(q + i * 32);
                lane[2 * i] = v.val[0];
                lane[2 * i + 1] = v.val[1];
            }
        }
    }
};

template <bool ternary>
inline void unpackGroupWeights(const uint8_t *w, int idx, int8x16_t dst[8]) {
    constexpr int pack = ternary ? 4 : 2;
    constexpr int bits = 8 / pack;
    const uint8x16_t mask = vdupq_n_u8((1 << bits) - 1);
    const uint8x16_t offset = vdupq_n_u8(ternary ? 1 : 8);
    const uint8_t *src = w + size_t(idx) * (128 / pack);
    for (int k = 0; k < 8 / pack; ++k) {
        uint8x16_t p = vld1q_u8(src + 16 * k);
        for (int b = 0; b < pack; ++b) {
            uint8x16_t code = vandq_u8(p, mask);
            dst[k * pack + b] = vreinterpretq_s8_u8(vsubq_u8(code, offset));
            if (b + 1 < pack) {
                p = vshrq_n_u8(p, bits);
            }
        }
    }
}

// Streaming single-row kernel (separate function to keep its stack frame tiny and spill-free).
// Folds the unsigned weight zero-point (8 for int4, 1 for ternary) out of the inner dot loop:
// sum((u_i - off) * a_i) == sum(u_i * a_i) - off * sum(a_i), which is bit-exact in int32.
template <bool ternary>
[[gnu::noinline]] void packedLinearRow1(const uint8_t *w, const __fp16 *scales, const Group *input,
                                        const float *bias, float *out, int groups, int begin,
                                        int end) {
    constexpr int pack = ternary ? 4 : 2;
    constexpr int groupBytes = 128 / pack;
    constexpr int offsetScalar = ternary ? 1 : 8;
    const uint8x16_t mask = vdupq_n_u8((1 << (8 / pack)) - 1);
    const size_t rowStride = size_t(groups) * groupBytes;
    int o = begin;
    for (; o + 4 <= end; o += 4) {
        float32x4_t sum = bias ? vld1q_f32(bias + o) : vdupq_n_f32(0.0f);
        const uint8_t *w0 = w + size_t(o) * rowStride;
        const uint8_t *w1 = w0 + rowStride;
        const uint8_t *w2 = w1 + rowStride;
        const uint8_t *w3 = w2 + rowStride;
        const __fp16 *s0 = scales + size_t(o) * groups;
        for (int g = 0; g < groups; ++g) {
            const Group &a = input[g];
            int32x4_t c0 = vdupq_n_s32(0), c1 = c0, c2 = c0, c3 = c0;
            if constexpr (!ternary) {
                for (int k = 0; k < 4; ++k) {
                    int8x16_t aLo = a.lane[2 * k];
                    int8x16_t aHi = a.lane[2 * k + 1];
                    uint8x16_t p0 = vld1q_u8(w0 + 16 * k);
                    uint8x16_t p1 = vld1q_u8(w1 + 16 * k);
                    uint8x16_t p2 = vld1q_u8(w2 + 16 * k);
                    uint8x16_t p3 = vld1q_u8(w3 + 16 * k);
                    c0 = vdotq_s32(c0, vreinterpretq_s8_u8(vandq_u8(p0, mask)), aLo);
                    c0 = vdotq_s32(c0, vreinterpretq_s8_u8(vshrq_n_u8(p0, 4)), aHi);
                    c1 = vdotq_s32(c1, vreinterpretq_s8_u8(vandq_u8(p1, mask)), aLo);
                    c1 = vdotq_s32(c1, vreinterpretq_s8_u8(vshrq_n_u8(p1, 4)), aHi);
                    c2 = vdotq_s32(c2, vreinterpretq_s8_u8(vandq_u8(p2, mask)), aLo);
                    c2 = vdotq_s32(c2, vreinterpretq_s8_u8(vshrq_n_u8(p2, 4)), aHi);
                    c3 = vdotq_s32(c3, vreinterpretq_s8_u8(vandq_u8(p3, mask)), aLo);
                    c3 = vdotq_s32(c3, vreinterpretq_s8_u8(vshrq_n_u8(p3, 4)), aHi);
                }
            } else {
                for (int k = 0; k < 2; ++k) {
                    int8x16_t a0 = a.lane[4 * k + 0];
                    int8x16_t a1 = a.lane[4 * k + 1];
                    int8x16_t a2 = a.lane[4 * k + 2];
                    int8x16_t a3 = a.lane[4 * k + 3];
                    auto accRow = [&](int32x4_t c, const uint8_t *src) {
                        uint8x16_t p = vld1q_u8(src + 16 * k);
                        c = vdotq_s32(c, vreinterpretq_s8_u8(vandq_u8(p, mask)), a0);
                        p = vshrq_n_u8(p, 2);
                        c = vdotq_s32(c, vreinterpretq_s8_u8(vandq_u8(p, mask)), a1);
                        p = vshrq_n_u8(p, 2);
                        c = vdotq_s32(c, vreinterpretq_s8_u8(vandq_u8(p, mask)), a2);
                        p = vshrq_n_u8(p, 2);
                        c = vdotq_s32(c, vreinterpretq_s8_u8(p), a3);
                        return c;
                    };
                    c0 = accRow(c0, w0);
                    c1 = accRow(c1, w1);
                    c2 = accRow(c2, w2);
                    c3 = accRow(c3, w3);
                }
            }
            w0 += groupBytes;
            w1 += groupBytes;
            w2 += groupBytes;
            w3 += groupBytes;
            int32x4_t dots = vsubq_s32(vpaddq_s32(vpaddq_s32(c0, c1), vpaddq_s32(c2, c3)),
                                       vdupq_n_s32(offsetScalar * a.sum));
            float scRaw[4] = {
                float(s0[g]),
                float(s0[groups + g]),
                float(s0[2 * groups + g]),
                float(s0[3 * groups + g]),
            };
            sum = vfmaq_f32(sum, vcvtq_f32_s32(dots), vmulq_n_f32(vld1q_f32(scRaw), a.scale));
        }
        vst1q_f32(out + o, sum);
    }
    for (; o < end; ++o) {
        float sum = bias ? bias[o] : 0.0f;
        const uint8_t *wo = w + size_t(o) * rowStride;
        const __fp16 *so = scales + size_t(o) * groups;
        for (int g = 0; g < groups; ++g) {
            const Group &a = input[g];
            int32x4_t acc = vdupq_n_s32(0);
            if constexpr (!ternary) {
                for (int k = 0; k < 4; ++k) {
                    uint8x16_t p = vld1q_u8(wo + 16 * k);
                    acc = vdotq_s32(acc, vreinterpretq_s8_u8(vandq_u8(p, mask)), a.lane[2 * k]);
                    acc = vdotq_s32(acc, vreinterpretq_s8_u8(vshrq_n_u8(p, 4)), a.lane[2 * k + 1]);
                }
            } else {
                for (int k = 0; k < 2; ++k) {
                    uint8x16_t p = vld1q_u8(wo + 16 * k);
                    acc = vdotq_s32(acc, vreinterpretq_s8_u8(vandq_u8(p, mask)), a.lane[4 * k + 0]);
                    p = vshrq_n_u8(p, 2);
                    acc = vdotq_s32(acc, vreinterpretq_s8_u8(vandq_u8(p, mask)), a.lane[4 * k + 1]);
                    p = vshrq_n_u8(p, 2);
                    acc = vdotq_s32(acc, vreinterpretq_s8_u8(vandq_u8(p, mask)), a.lane[4 * k + 2]);
                    p = vshrq_n_u8(p, 2);
                    acc = vdotq_s32(acc, vreinterpretq_s8_u8(p), a.lane[4 * k + 3]);
                }
            }
            wo += groupBytes;
            int32_t dotVal = vaddvq_s32(acc) - offsetScalar * a.sum;
            sum += dotVal * (float(so[g]) * a.scale);
        }
        out[o] = sum;
    }
}

// input is laid out group-major: input[g * rows + t] for sequential streaming across rows.
template <bool ternary>
void packedLinear(const uint8_t *w, const __fp16 *scales, const Group *input, const float *bias,
                  float *out, int rows, int cols, int groups, int begin, int end) {
    if (rows == 1) {
        packedLinearRow1<ternary>(w, scales, input, bias, out, groups, begin, end);
        return;
    }

    // Multi-row tiled kernel: 4 output channels x 4 input rows in NEON registers.
    // Accumulates in a contiguous L1-resident [rows x 4] tile and writes strided output once.
    vector<float> tile(size_t(rows) * 4);
    int o = begin;
    for (; o + 4 <= end; o += 4) {
        float32x4_t bvec = bias ? vld1q_f32(bias + o) : vdupq_n_f32(0.0f);
        for (int t = 0; t < rows; ++t) {
            vst1q_f32(tile.data() + t * 4, bvec);
        }
        for (int g = 0; g < groups; ++g) {
            int8x16_t w0[8], w1[8], w2[8], w3[8];
            unpackGroupWeights<ternary>(w, (o + 0) * groups + g, w0);
            unpackGroupWeights<ternary>(w, (o + 1) * groups + g, w1);
            unpackGroupWeights<ternary>(w, (o + 2) * groups + g, w2);
            unpackGroupWeights<ternary>(w, (o + 3) * groups + g, w3);
            float scArr[4] = {
                float(scales[(o + 0) * groups + g]),
                float(scales[(o + 1) * groups + g]),
                float(scales[(o + 2) * groups + g]),
                float(scales[(o + 3) * groups + g]),
            };
            float32x4_t sc = vld1q_f32(scArr);
            const Group *gIn = input + size_t(g) * rows;

            int t = 0;
            for (; t + 4 <= rows; t += 4) {
                int32x4_t c00 = vdupq_n_s32(0), c01 = c00, c02 = c00, c03 = c00;
                int32x4_t c10 = c00, c11 = c00, c12 = c00, c13 = c00;
                int32x4_t c20 = c00, c21 = c00, c22 = c00, c23 = c00;
                int32x4_t c30 = c00, c31 = c00, c32 = c00, c33 = c00;
                const Group &a0 = gIn[t + 0];
                const Group &a1 = gIn[t + 1];
                const Group &a2 = gIn[t + 2];
                const Group &a3 = gIn[t + 3];
                for (int k = 0; k < 8; ++k) {
                    int8x16_t wk0 = w0[k], wk1 = w1[k], wk2 = w2[k], wk3 = w3[k];
                    int8x16_t x0 = a0.lane[k];
                    c00 = vdotq_s32(c00, wk0, x0);
                    c01 = vdotq_s32(c01, wk1, x0);
                    c02 = vdotq_s32(c02, wk2, x0);
                    c03 = vdotq_s32(c03, wk3, x0);
                    int8x16_t x1 = a1.lane[k];
                    c10 = vdotq_s32(c10, wk0, x1);
                    c11 = vdotq_s32(c11, wk1, x1);
                    c12 = vdotq_s32(c12, wk2, x1);
                    c13 = vdotq_s32(c13, wk3, x1);
                    int8x16_t x2 = a2.lane[k];
                    c20 = vdotq_s32(c20, wk0, x2);
                    c21 = vdotq_s32(c21, wk1, x2);
                    c22 = vdotq_s32(c22, wk2, x2);
                    c23 = vdotq_s32(c23, wk3, x2);
                    int8x16_t x3 = a3.lane[k];
                    c30 = vdotq_s32(c30, wk0, x3);
                    c31 = vdotq_s32(c31, wk1, x3);
                    c32 = vdotq_s32(c32, wk2, x3);
                    c33 = vdotq_s32(c33, wk3, x3);
                }
                int32x4_t d0 = vpaddq_s32(vpaddq_s32(c00, c01), vpaddq_s32(c02, c03));
                int32x4_t d1 = vpaddq_s32(vpaddq_s32(c10, c11), vpaddq_s32(c12, c13));
                int32x4_t d2 = vpaddq_s32(vpaddq_s32(c20, c21), vpaddq_s32(c22, c23));
                int32x4_t d3 = vpaddq_s32(vpaddq_s32(c30, c31), vpaddq_s32(c32, c33));
                float *dst = tile.data() + t * 4;
                vst1q_f32(dst + 0, vfmaq_f32(vld1q_f32(dst + 0), vcvtq_f32_s32(d0), vmulq_n_f32(sc, a0.scale)));
                vst1q_f32(dst + 4, vfmaq_f32(vld1q_f32(dst + 4), vcvtq_f32_s32(d1), vmulq_n_f32(sc, a1.scale)));
                vst1q_f32(dst + 8, vfmaq_f32(vld1q_f32(dst + 8), vcvtq_f32_s32(d2), vmulq_n_f32(sc, a2.scale)));
                vst1q_f32(dst + 12, vfmaq_f32(vld1q_f32(dst + 12), vcvtq_f32_s32(d3), vmulq_n_f32(sc, a3.scale)));
            }
            for (; t < rows; ++t) {
                const Group &a = gIn[t];
                int32x4_t c0 = vdupq_n_s32(0), c1 = c0, c2 = c0, c3 = c0;
                for (int k = 0; k < 8; ++k) {
                    int8x16_t ak = a.lane[k];
                    c0 = vdotq_s32(c0, w0[k], ak);
                    c1 = vdotq_s32(c1, w1[k], ak);
                    c2 = vdotq_s32(c2, w2[k], ak);
                    c3 = vdotq_s32(c3, w3[k], ak);
                }
                int32x4_t d0 = vpaddq_s32(vpaddq_s32(c0, c1), vpaddq_s32(c2, c3));
                float *dst = tile.data() + t * 4;
                vst1q_f32(dst, vfmaq_f32(vld1q_f32(dst), vcvtq_f32_s32(d0), vmulq_n_f32(sc, a.scale)));
            }
        }
        for (int t = 0; t < rows; ++t) {
            vst1q_f32(out + size_t(t) * cols + o, vld1q_f32(tile.data() + t * 4));
        }
    }
    for (; o < end; ++o) {
        float bval = bias ? bias[o] : 0.0f;
        for (int t = 0; t < rows; ++t) {
            tile[t] = bval;
        }
        for (int g = 0; g < groups; ++g) {
            int idx = o * groups + g;
            int8x16_t wt[8];
            unpackGroupWeights<ternary>(w, idx, wt);
            float scale = scales[idx];
            const Group *gIn = input + size_t(g) * rows;
            for (int t = 0; t < rows; ++t) {
                const Group &a = gIn[t];
                int32x4_t acc = vdupq_n_s32(0);
                for (int k = 0; k < 8; ++k) {
                    acc = vdotq_s32(acc, wt[k], a.lane[k]);
                }
                tile[t] += vaddvq_s32(acc) * (scale * a.scale);
            }
        }
        for (int t = 0; t < rows; ++t) {
            out[size_t(t) * cols + o] = tile[t];
        }
    }
}

// 4x4 NEON-tiled FP32 matrix multiplication: y[t][o] = (bias ? bias[o] : 0) + dot(x[t], w[o]).
void fp32LinearRange(const float *x, const float *w, const float *bias, float *y, int in, int out,
                     int tBegin, int tEnd, int oBegin, int oEnd) {
    int t = tBegin;
    for (; t + 4 <= tEnd; t += 4) {
        const float *x0 = x + size_t(t + 0) * in;
        const float *x1 = x + size_t(t + 1) * in;
        const float *x2 = x + size_t(t + 2) * in;
        const float *x3 = x + size_t(t + 3) * in;
        float *y0 = y + size_t(t + 0) * out;
        float *y1 = y + size_t(t + 1) * out;
        float *y2 = y + size_t(t + 2) * out;
        float *y3 = y + size_t(t + 3) * out;
        int o = oBegin;
        for (; o + 4 <= oEnd; o += 4) {
            const float *w0 = w + size_t(o + 0) * in;
            const float *w1 = w + size_t(o + 1) * in;
            const float *w2 = w + size_t(o + 2) * in;
            const float *w3 = w + size_t(o + 3) * in;
            float32x4_t c00 = vdupq_n_f32(0), c01 = c00, c02 = c00, c03 = c00;
            float32x4_t c10 = c00, c11 = c00, c12 = c00, c13 = c00;
            float32x4_t c20 = c00, c21 = c00, c22 = c00, c23 = c00;
            float32x4_t c30 = c00, c31 = c00, c32 = c00, c33 = c00;
            int k = 0;
            for (; k + 4 <= in; k += 4) {
                float32x4_t wk0 = vld1q_f32(w0 + k);
                float32x4_t wk1 = vld1q_f32(w1 + k);
                float32x4_t wk2 = vld1q_f32(w2 + k);
                float32x4_t wk3 = vld1q_f32(w3 + k);
                float32x4_t xk0 = vld1q_f32(x0 + k);
                c00 = vfmaq_f32(c00, xk0, wk0);
                c01 = vfmaq_f32(c01, xk0, wk1);
                c02 = vfmaq_f32(c02, xk0, wk2);
                c03 = vfmaq_f32(c03, xk0, wk3);
                float32x4_t xk1 = vld1q_f32(x1 + k);
                c10 = vfmaq_f32(c10, xk1, wk0);
                c11 = vfmaq_f32(c11, xk1, wk1);
                c12 = vfmaq_f32(c12, xk1, wk2);
                c13 = vfmaq_f32(c13, xk1, wk3);
                float32x4_t xk2 = vld1q_f32(x2 + k);
                c20 = vfmaq_f32(c20, xk2, wk0);
                c21 = vfmaq_f32(c21, xk2, wk1);
                c22 = vfmaq_f32(c22, xk2, wk2);
                c23 = vfmaq_f32(c23, xk2, wk3);
                float32x4_t xk3 = vld1q_f32(x3 + k);
                c30 = vfmaq_f32(c30, xk3, wk0);
                c31 = vfmaq_f32(c31, xk3, wk1);
                c32 = vfmaq_f32(c32, xk3, wk2);
                c33 = vfmaq_f32(c33, xk3, wk3);
            }
            float32x4_t bvec = bias ? vld1q_f32(bias + o) : vdupq_n_f32(0.0f);
            float32x4_t r0 = vaddq_f32(bvec, vpaddq_f32(vpaddq_f32(c00, c01), vpaddq_f32(c02, c03)));
            float32x4_t r1 = vaddq_f32(bvec, vpaddq_f32(vpaddq_f32(c10, c11), vpaddq_f32(c12, c13)));
            float32x4_t r2 = vaddq_f32(bvec, vpaddq_f32(vpaddq_f32(c20, c21), vpaddq_f32(c22, c23)));
            float32x4_t r3 = vaddq_f32(bvec, vpaddq_f32(vpaddq_f32(c30, c31), vpaddq_f32(c32, c33)));
            if (k < in) {
                float tail0[4], tail1[4], tail2[4], tail3[4];
                vst1q_f32(tail0, r0);
                vst1q_f32(tail1, r1);
                vst1q_f32(tail2, r2);
                vst1q_f32(tail3, r3);
                const float *ws[4] = {w0, w1, w2, w3};
                for (int j = 0; j < 4; ++j) {
                    for (int kk = k; kk < in; ++kk) {
                        tail0[j] += x0[kk] * ws[j][kk];
                        tail1[j] += x1[kk] * ws[j][kk];
                        tail2[j] += x2[kk] * ws[j][kk];
                        tail3[j] += x3[kk] * ws[j][kk];
                    }
                }
                r0 = vld1q_f32(tail0);
                r1 = vld1q_f32(tail1);
                r2 = vld1q_f32(tail2);
                r3 = vld1q_f32(tail3);
            }
            vst1q_f32(y0 + o, r0);
            vst1q_f32(y1 + o, r1);
            vst1q_f32(y2 + o, r2);
            vst1q_f32(y3 + o, r3);
        }
        for (; o < oEnd; ++o) {
            const float *wo = w + size_t(o) * in;
            float bval = bias ? bias[o] : 0.0f;
            y0[o] = bval + dot(x0, wo, in);
            y1[o] = bval + dot(x1, wo, in);
            y2[o] = bval + dot(x2, wo, in);
            y3[o] = bval + dot(x3, wo, in);
        }
    }
    for (; t < tEnd; ++t) {
        const float *xt = x + size_t(t) * in;
        float *yt = y + size_t(t) * out;
        int o = oBegin;
        for (; o + 4 <= oEnd; o += 4) {
            const float *w0 = w + size_t(o + 0) * in;
            const float *w1 = w + size_t(o + 1) * in;
            const float *w2 = w + size_t(o + 2) * in;
            const float *w3 = w + size_t(o + 3) * in;
            float32x4_t c0 = vdupq_n_f32(0), c1 = c0, c2 = c0, c3 = c0;
            int k = 0;
            for (; k + 4 <= in; k += 4) {
                float32x4_t xk = vld1q_f32(xt + k);
                c0 = vfmaq_f32(c0, xk, vld1q_f32(w0 + k));
                c1 = vfmaq_f32(c1, xk, vld1q_f32(w1 + k));
                c2 = vfmaq_f32(c2, xk, vld1q_f32(w2 + k));
                c3 = vfmaq_f32(c3, xk, vld1q_f32(w3 + k));
            }
            float32x4_t bvec = bias ? vld1q_f32(bias + o) : vdupq_n_f32(0.0f);
            float32x4_t res = vaddq_f32(bvec, vpaddq_f32(vpaddq_f32(c0, c1), vpaddq_f32(c2, c3)));
            if (k < in) {
                float tail[4];
                vst1q_f32(tail, res);
                const float *ws[4] = {w0, w1, w2, w3};
                for (int j = 0; j < 4; ++j) {
                    for (int kk = k; kk < in; ++kk) {
                        tail[j] += xt[kk] * ws[j][kk];
                    }
                }
                res = vld1q_f32(tail);
            }
            vst1q_f32(yt + o, res);
        }
        for (; o < oEnd; ++o) {
            yt[o] = (bias ? bias[o] : 0.0f) + dot(xt, w + size_t(o) * in, in);
        }
    }
}

void softmaxNeon(float *scores, int n) {
    float32x4_t vmax = vdupq_n_f32(scores[0]);
    int i = 0;
    for (; i + 4 <= n; i += 4) {
        vmax = vmaxq_f32(vmax, vld1q_f32(scores + i));
    }
    float peak = vmaxvq_f32(vmax);
    for (; i < n; ++i) {
        peak = max(peak, scores[i]);
    }
    float32x4_t vpeak = vdupq_n_f32(peak);
    float32x4_t vsum = vdupq_n_f32(0.0f);
    i = 0;
    for (; i + 4 <= n; i += 4) {
        float32x4_t e = vexp_f32(vsubq_f32(vld1q_f32(scores + i), vpeak));
        vst1q_f32(scores + i, e);
        vsum = vaddq_f32(vsum, e);
    }
    float sum = vaddvq_f32(vsum);
    for (; i < n; ++i) {
        float e = expf(scores[i] - peak);
        scores[i] = e;
        sum += e;
    }
    float invSum = 1.0f / sum;
    float32x4_t vinv = vdupq_n_f32(invSum);
    i = 0;
    for (; i + 4 <= n; i += 4) {
        vst1q_f32(scores + i, vmulq_f32(vld1q_f32(scores + i), vinv));
    }
    for (; i < n; ++i) {
        scores[i] *= invSum;
    }
}

} // namespace

class Model {
    Mapping file;
    unordered_map<string, Entry> tensors;
    Workers workers;

    const float *floats(const string &name, size_t n) const {
        auto &e = tensors.at(name);
        require(e.type == 0 && e.size == 4 * n);
        return reinterpret_cast<const float *>(file.data + e.offset);
    }

    const float *optionalBias(const string &name, int out) const {
        auto it = tensors.find(name + ".bias");
        if (it == tensors.end()) {
            return nullptr;
        }
        require(it->second.type == 0 && it->second.size == size_t(4 * out));
        return reinterpret_cast<const float *>(file.data + it->second.offset);
    }

    // Group-major quantized activations: result[g * rows + t].
    vector<Group> quantizeInput(const Vec &x, int in, bool ternary) {
        require(x.size() % in == 0 && in % 128 == 0);
        int rows = int(x.size() / in);
        int ng = in / 128;
        vector<Group> input(size_t(rows) * ng);
        if (rows >= 8) {
            workers.parallel(rows, [&](int a, int b) {
                for (int t = a; t < b; ++t) {
                    const float *row = x.data() + size_t(t) * in;
                    for (int g = 0; g < ng; ++g) {
                        input[size_t(g) * rows + t].quantize(row + g * 128, ternary);
                    }
                }
            });
        } else {
            for (int t = 0; t < rows; ++t) {
                const float *row = x.data() + size_t(t) * in;
                for (int g = 0; g < ng; ++g) {
                    input[size_t(g) * rows + t].quantize(row + g * 128, ternary);
                }
            }
        }
        return input;
    }

    Vec linearFromQuantized(const vector<Group> &input, int rows, uint32_t expectedType,
                            const string &name, int in, int out) {
        auto &e = tensors.at(name == "dec.proj_out" ? name : name + ".weight");
        require(e.type == expectedType && e.dim[0] == uint32_t(out) && e.dim[1] == uint32_t(in));
        int ng = in / 128;
        require((e.type == 3 || e.type == 4) && e.size == size_t(out * in / (e.type == 3 ? 4 : 2)) &&
                e.scaleBytes == size_t(2 * out * ng));
        const float *bias = optionalBias(name, out);
        auto scales = reinterpret_cast<const __fp16 *>(file.data + e.scale);
        Vec y(size_t(rows) * out);
        workers.parallel(out, [&](int a, int b) {
            auto kernel = e.type == 3 ? packedLinear<true> : packedLinear<false>;
            kernel(file.data + e.offset, scales, input.data(), bias, y.data(), rows, out, ng, a, b);
        });
        return y;
    }

    Vec linear(const Vec &x, const string &name, int in, int out) {
        auto &e = tensors.at(name == "dec.proj_out" ? name : name + ".weight");
        require(e.dim[0] == uint32_t(out) && e.dim[1] == uint32_t(in) && x.size() % in == 0);
        int rows = int(x.size() / in);
        if (e.type == 0) {
            const float *w = floats(name + ".weight", size_t(out) * in);
            const float *bias = optionalBias(name, out);
            Vec y(size_t(rows) * out);
            if (rows >= 4) {
                workers.parallel(rows, [&](int a, int b) {
                    fp32LinearRange(x.data(), w, bias, y.data(), in, out, a, b, 0, out);
                });
            } else {
                workers.parallel(out, [&](int a, int b) {
                    fp32LinearRange(x.data(), w, bias, y.data(), in, out, 0, rows, a, b);
                });
            }
            return y;
        }
        require(e.type == 3 || e.type == 4);
        auto input = quantizeInput(x, in, e.type == 3);
        return linearFromQuantized(input, rows, e.type, name, in, out);
    }

    Vec norm(Vec x, const string &name, int width) {
        const float *w = floats(name + ".weight", width);
        int rows = int(x.size() / width);
        auto runRange = [&](int a, int b) {
            for (int r = a; r < b; ++r) {
                float *row = x.data() + size_t(r) * width;
                float scale = 1.0f / sqrtf(dot(row, row, width) / width + eps);
                float32x4_t vs = vdupq_n_f32(scale);
                int j = 0;
                for (; j + 16 <= width; j += 16) {
                    vst1q_f32(row + j + 0, vmulq_f32(vmulq_f32(vld1q_f32(row + j + 0), vs), vld1q_f32(w + j + 0)));
                    vst1q_f32(row + j + 4, vmulq_f32(vmulq_f32(vld1q_f32(row + j + 4), vs), vld1q_f32(w + j + 4)));
                    vst1q_f32(row + j + 8, vmulq_f32(vmulq_f32(vld1q_f32(row + j + 8), vs), vld1q_f32(w + j + 8)));
                    vst1q_f32(row + j + 12, vmulq_f32(vmulq_f32(vld1q_f32(row + j + 12), vs), vld1q_f32(w + j + 12)));
                }
                for (; j + 4 <= width; j += 4) {
                    vst1q_f32(row + j, vmulq_f32(vmulq_f32(vld1q_f32(row + j), vs), vld1q_f32(w + j)));
                }
                for (; j < width; ++j) {
                    row[j] *= scale * w[j];
                }
            }
        };
        if (rows >= 64) {
            workers.parallel(rows, runRange);
        } else {
            runRange(0, rows);
        }
        return x;
    }

    void rotary(Vec &x, int heads, int dim, int pos) {
        int rows = int(x.size()) / (dim * heads);
        int half = dim / 2;
        vector<float> omega(half);
        for (int j = 0; j < half; ++j) {
            omega[j] = powf(10000.f, -2.f * j / dim);
        }
        auto runRange = [&](int a, int b) {
            vector<float> cosv(half), sinv(half);
            for (int t = a; t < b; ++t) {
                float pt = float(pos + t);
                for (int j = 0; j < half; ++j) {
                    float angle = pt * omega[j];
                    cosv[j] = cosf(angle);
                    sinv[j] = sinf(angle);
                }
                for (int h = 0; h < heads; ++h) {
                    float *lo = x.data() + (size_t(t) * heads + h) * dim;
                    float *hi = lo + half;
                    int j = 0;
                    for (; j + 4 <= half; j += 4) {
                        float32x4_t va = vld1q_f32(lo + j);
                        float32x4_t vb = vld1q_f32(hi + j);
                        float32x4_t vc = vld1q_f32(cosv.data() + j);
                        float32x4_t vs = vld1q_f32(sinv.data() + j);
                        vst1q_f32(lo + j, vfmsq_f32(vmulq_f32(va, vc), vb, vs));
                        vst1q_f32(hi + j, vfmaq_f32(vmulq_f32(vb, vc), va, vs));
                    }
                    for (; j < half; ++j) {
                        float a0 = lo[j], b0 = hi[j], c = cosv[j], s = sinv[j];
                        lo[j] = a0 * c - b0 * s;
                        hi[j] = b0 * c + a0 * s;
                    }
                }
            }
        };
        if (rows >= 32) {
            workers.parallel(rows, runRange);
        } else {
            runRange(0, rows);
        }
    }

    // Parallel head-major 4x4 NEON-tiled encoder self-attention (8 heads, dim = 96).
    Vec encoderAttention(const Vec &q, const Vec &k, const Vec &v, int dim) {
        constexpr int heads = 8;
        int frames = int(q.size()) / (dim * heads);
        require(frames > 0 && dim % 16 == 0 && q.size() == k.size() && k.size() == v.size());
        Vec y(q.size());
        float scale = 1.0f / sqrtf(float(dim));
        float32x4_t vscale = vdupq_n_f32(scale);

        workers.parallel(heads, [&](int hBegin, int hEnd) {
            Vec qh(size_t(frames) * dim), kh(size_t(frames) * dim), vh(size_t(frames) * dim);
            Vec scores4(size_t(frames) * 4);
            for (int h = hBegin; h < hEnd; ++h) {
                for (int t = 0; t < frames; ++t) {
                    size_t srcOff = (size_t(t) * heads + h) * dim;
                    size_t dstOff = size_t(t) * dim;
                    memcpy(qh.data() + dstOff, q.data() + srcOff, size_t(dim) * sizeof(float));
                    memcpy(kh.data() + dstOff, k.data() + srcOff, size_t(dim) * sizeof(float));
                    memcpy(vh.data() + dstOff, v.data() + srcOff, size_t(dim) * sizeof(float));
                }

                int t = 0;
                for (; t + 4 <= frames; t += 4) {
                    const float *q0 = qh.data() + size_t(t + 0) * dim;
                    const float *q1 = qh.data() + size_t(t + 1) * dim;
                    const float *q2 = qh.data() + size_t(t + 2) * dim;
                    const float *q3 = qh.data() + size_t(t + 3) * dim;
                    float *s0 = scores4.data() + size_t(0) * frames;
                    float *s1 = scores4.data() + size_t(1) * frames;
                    float *s2 = scores4.data() + size_t(2) * frames;
                    float *s3 = scores4.data() + size_t(3) * frames;

                    // 4x4 NEON-tiled Q * K^T.
                    int kt = 0;
                    for (; kt + 4 <= frames; kt += 4) {
                        const float *k0 = kh.data() + size_t(kt + 0) * dim;
                        const float *k1 = kh.data() + size_t(kt + 1) * dim;
                        const float *k2 = kh.data() + size_t(kt + 2) * dim;
                        const float *k3 = kh.data() + size_t(kt + 3) * dim;
                        float32x4_t c00 = vdupq_n_f32(0), c01 = c00, c02 = c00, c03 = c00;
                        float32x4_t c10 = c00, c11 = c00, c12 = c00, c13 = c00;
                        float32x4_t c20 = c00, c21 = c00, c22 = c00, c23 = c00;
                        float32x4_t c30 = c00, c31 = c00, c32 = c00, c33 = c00;
                        for (int d = 0; d < dim; d += 4) {
                            float32x4_t kd0 = vld1q_f32(k0 + d);
                            float32x4_t kd1 = vld1q_f32(k1 + d);
                            float32x4_t kd2 = vld1q_f32(k2 + d);
                            float32x4_t kd3 = vld1q_f32(k3 + d);
                            float32x4_t qd0 = vld1q_f32(q0 + d);
                            c00 = vfmaq_f32(c00, qd0, kd0);
                            c01 = vfmaq_f32(c01, qd0, kd1);
                            c02 = vfmaq_f32(c02, qd0, kd2);
                            c03 = vfmaq_f32(c03, qd0, kd3);
                            float32x4_t qd1 = vld1q_f32(q1 + d);
                            c10 = vfmaq_f32(c10, qd1, kd0);
                            c11 = vfmaq_f32(c11, qd1, kd1);
                            c12 = vfmaq_f32(c12, qd1, kd2);
                            c13 = vfmaq_f32(c13, qd1, kd3);
                            float32x4_t qd2 = vld1q_f32(q2 + d);
                            c20 = vfmaq_f32(c20, qd2, kd0);
                            c21 = vfmaq_f32(c21, qd2, kd1);
                            c22 = vfmaq_f32(c22, qd2, kd2);
                            c23 = vfmaq_f32(c23, qd2, kd3);
                            float32x4_t qd3 = vld1q_f32(q3 + d);
                            c30 = vfmaq_f32(c30, qd3, kd0);
                            c31 = vfmaq_f32(c31, qd3, kd1);
                            c32 = vfmaq_f32(c32, qd3, kd2);
                            c33 = vfmaq_f32(c33, qd3, kd3);
                        }
                        vst1q_f32(s0 + kt, vmulq_f32(vpaddq_f32(vpaddq_f32(c00, c01), vpaddq_f32(c02, c03)), vscale));
                        vst1q_f32(s1 + kt, vmulq_f32(vpaddq_f32(vpaddq_f32(c10, c11), vpaddq_f32(c12, c13)), vscale));
                        vst1q_f32(s2 + kt, vmulq_f32(vpaddq_f32(vpaddq_f32(c20, c21), vpaddq_f32(c22, c23)), vscale));
                        vst1q_f32(s3 + kt, vmulq_f32(vpaddq_f32(vpaddq_f32(c30, c31), vpaddq_f32(c32, c33)), vscale));
                    }
                    for (; kt < frames; ++kt) {
                        const float *kv = kh.data() + size_t(kt) * dim;
                        s0[kt] = dot(q0, kv, dim) * scale;
                        s1[kt] = dot(q1, kv, dim) * scale;
                        s2[kt] = dot(q2, kv, dim) * scale;
                        s3[kt] = dot(q3, kv, dim) * scale;
                    }

                    softmaxNeon(s0, frames);
                    softmaxNeon(s1, frames);
                    softmaxNeon(s2, frames);
                    softmaxNeon(s3, frames);

                    // 4 queries x 16 dims NEON scores * V.
                    float *y0 = y.data() + (size_t(t + 0) * heads + h) * dim;
                    float *y1 = y.data() + (size_t(t + 1) * heads + h) * dim;
                    float *y2 = y.data() + (size_t(t + 2) * heads + h) * dim;
                    float *y3 = y.data() + (size_t(t + 3) * heads + h) * dim;
                    int d = 0;
                    for (; d + 16 <= dim; d += 16) {
                        float32x4_t a00 = vdupq_n_f32(0), a01 = a00, a02 = a00, a03 = a00;
                        float32x4_t a10 = a00, a11 = a00, a12 = a00, a13 = a00;
                        float32x4_t a20 = a00, a21 = a00, a22 = a00, a23 = a00;
                        float32x4_t a30 = a00, a31 = a00, a32 = a00, a33 = a00;
                        for (int kt2 = 0; kt2 < frames; ++kt2) {
                            const float *vr = vh.data() + size_t(kt2) * dim + d;
                            float32x4_t v0 = vld1q_f32(vr + 0);
                            float32x4_t v1 = vld1q_f32(vr + 4);
                            float32x4_t v2 = vld1q_f32(vr + 8);
                            float32x4_t v3 = vld1q_f32(vr + 12);
                            float f0 = s0[kt2];
                            a00 = vfmaq_n_f32(a00, v0, f0);
                            a01 = vfmaq_n_f32(a01, v1, f0);
                            a02 = vfmaq_n_f32(a02, v2, f0);
                            a03 = vfmaq_n_f32(a03, v3, f0);
                            float f1 = s1[kt2];
                            a10 = vfmaq_n_f32(a10, v0, f1);
                            a11 = vfmaq_n_f32(a11, v1, f1);
                            a12 = vfmaq_n_f32(a12, v2, f1);
                            a13 = vfmaq_n_f32(a13, v3, f1);
                            float f2 = s2[kt2];
                            a20 = vfmaq_n_f32(a20, v0, f2);
                            a21 = vfmaq_n_f32(a21, v1, f2);
                            a22 = vfmaq_n_f32(a22, v2, f2);
                            a23 = vfmaq_n_f32(a23, v3, f2);
                            float f3 = s3[kt2];
                            a30 = vfmaq_n_f32(a30, v0, f3);
                            a31 = vfmaq_n_f32(a31, v1, f3);
                            a32 = vfmaq_n_f32(a32, v2, f3);
                            a33 = vfmaq_n_f32(a33, v3, f3);
                        }
                        vst1q_f32(y0 + d + 0, a00); vst1q_f32(y0 + d + 4, a01);
                        vst1q_f32(y0 + d + 8, a02); vst1q_f32(y0 + d + 12, a03);
                        vst1q_f32(y1 + d + 0, a10); vst1q_f32(y1 + d + 4, a11);
                        vst1q_f32(y1 + d + 8, a12); vst1q_f32(y1 + d + 12, a13);
                        vst1q_f32(y2 + d + 0, a20); vst1q_f32(y2 + d + 4, a21);
                        vst1q_f32(y2 + d + 8, a22); vst1q_f32(y2 + d + 12, a23);
                        vst1q_f32(y3 + d + 0, a30); vst1q_f32(y3 + d + 4, a31);
                        vst1q_f32(y3 + d + 8, a32); vst1q_f32(y3 + d + 12, a33);
                    }
                    for (; d < dim; d += 4) {
                        float32x4_t a0 = vdupq_n_f32(0), a1 = a0, a2 = a0, a3 = a0;
                        for (int kt2 = 0; kt2 < frames; ++kt2) {
                            float32x4_t vr = vld1q_f32(vh.data() + size_t(kt2) * dim + d);
                            a0 = vfmaq_n_f32(a0, vr, s0[kt2]);
                            a1 = vfmaq_n_f32(a1, vr, s1[kt2]);
                            a2 = vfmaq_n_f32(a2, vr, s2[kt2]);
                            a3 = vfmaq_n_f32(a3, vr, s3[kt2]);
                        }
                        vst1q_f32(y0 + d, a0);
                        vst1q_f32(y1 + d, a1);
                        vst1q_f32(y2 + d, a2);
                        vst1q_f32(y3 + d, a3);
                    }
                }

                // Remaining 0..3 query rows.
                for (; t < frames; ++t) {
                    const float *qt = qh.data() + size_t(t) * dim;
                    float *s0 = scores4.data();
                    int kt = 0;
                    for (; kt + 4 <= frames; kt += 4) {
                        const float *k0 = kh.data() + size_t(kt + 0) * dim;
                        const float *k1 = kh.data() + size_t(kt + 1) * dim;
                        const float *k2 = kh.data() + size_t(kt + 2) * dim;
                        const float *k3 = kh.data() + size_t(kt + 3) * dim;
                        float32x4_t c0 = vdupq_n_f32(0), c1 = c0, c2 = c0, c3 = c0;
                        for (int d = 0; d < dim; d += 4) {
                            float32x4_t qd = vld1q_f32(qt + d);
                            c0 = vfmaq_f32(c0, qd, vld1q_f32(k0 + d));
                            c1 = vfmaq_f32(c1, qd, vld1q_f32(k1 + d));
                            c2 = vfmaq_f32(c2, qd, vld1q_f32(k2 + d));
                            c3 = vfmaq_f32(c3, qd, vld1q_f32(k3 + d));
                        }
                        vst1q_f32(s0 + kt, vmulq_f32(vpaddq_f32(vpaddq_f32(c0, c1), vpaddq_f32(c2, c3)), vscale));
                    }
                    for (; kt < frames; ++kt) {
                        s0[kt] = dot(qt, kh.data() + size_t(kt) * dim, dim) * scale;
                    }
                    softmaxNeon(s0, frames);
                    float *yt = y.data() + (size_t(t) * heads + h) * dim;
                    for (int d = 0; d < dim; d += 16) {
                        float32x4_t a0 = vdupq_n_f32(0), a1 = a0, a2 = a0, a3 = a0;
                        for (int kt2 = 0; kt2 < frames; ++kt2) {
                            const float *vr = vh.data() + size_t(kt2) * dim + d;
                            float f = s0[kt2];
                            a0 = vfmaq_n_f32(a0, vld1q_f32(vr + 0), f);
                            a1 = vfmaq_n_f32(a1, vld1q_f32(vr + 4), f);
                            a2 = vfmaq_n_f32(a2, vld1q_f32(vr + 8), f);
                            a3 = vfmaq_n_f32(a3, vld1q_f32(vr + 12), f);
                        }
                        vst1q_f32(yt + d + 0, a0); vst1q_f32(yt + d + 4, a1);
                        vst1q_f32(yt + d + 8, a2); vst1q_f32(yt + d + 12, a3);
                    }
                }
            }
        });
        return y;
    }

    // Parallel single-query attention with head-major contiguous KV cache: kHeads[kh][t * dim + d].
    // Pairs 2 query heads per KV head when kvHeads * 2 == heads (self-attention) to halve K/V reads.
    void decoderAttention(const Vec &q, const Vec *kHeads, const Vec *vHeads, int dim, int kvHeads,
                          Vec &out, Vec &scoresBuf, int scoreStride) {
        constexpr int heads = 8;
        int keys = int(kHeads[0].size()) / dim;
        require(keys > 0 && keys <= scoreStride && dim % 16 == 0 && kvHeads > 0 &&
                heads % kvHeads == 0 && q.size() == size_t(heads * dim) &&
                out.size() == q.size() && scoresBuf.size() >= size_t(heads) * scoreStride);
        float scale = 1.0f / sqrtf(float(dim));
        float32x4_t vscale = vdupq_n_f32(scale);
        int groupSize = heads / kvHeads;

        auto runKvRange = [&](int khBegin, int khEnd) {
            if (groupSize == 2) {
                for (int khIdx = khBegin; khIdx < khEnd; ++khIdx) {
                    int h0 = khIdx * 2;
                    int h1 = h0 + 1;
                    const float *qh0 = q.data() + size_t(h0) * dim;
                    const float *qh1 = q.data() + size_t(h1) * dim;
                    const float *kh = kHeads[khIdx].data();
                    const float *vh = vHeads[khIdx].data();
                    float *s0 = scoresBuf.data() + size_t(h0) * scoreStride;
                    float *s1 = scoresBuf.data() + size_t(h1) * scoreStride;

                    int kt = 0;
                    for (; kt + 4 <= keys; kt += 4) {
                        const float *k0 = kh + size_t(kt + 0) * dim;
                        const float *k1 = kh + size_t(kt + 1) * dim;
                        const float *k2 = kh + size_t(kt + 2) * dim;
                        const float *k3 = kh + size_t(kt + 3) * dim;
                        float32x4_t c00 = vdupq_n_f32(0), c01 = c00, c02 = c00, c03 = c00;
                        float32x4_t c10 = c00, c11 = c00, c12 = c00, c13 = c00;
                        for (int d = 0; d < dim; d += 4) {
                            float32x4_t kd0 = vld1q_f32(k0 + d);
                            float32x4_t kd1 = vld1q_f32(k1 + d);
                            float32x4_t kd2 = vld1q_f32(k2 + d);
                            float32x4_t kd3 = vld1q_f32(k3 + d);
                            float32x4_t qd0 = vld1q_f32(qh0 + d);
                            c00 = vfmaq_f32(c00, qd0, kd0);
                            c01 = vfmaq_f32(c01, qd0, kd1);
                            c02 = vfmaq_f32(c02, qd0, kd2);
                            c03 = vfmaq_f32(c03, qd0, kd3);
                            float32x4_t qd1 = vld1q_f32(qh1 + d);
                            c10 = vfmaq_f32(c10, qd1, kd0);
                            c11 = vfmaq_f32(c11, qd1, kd1);
                            c12 = vfmaq_f32(c12, qd1, kd2);
                            c13 = vfmaq_f32(c13, qd1, kd3);
                        }
                        vst1q_f32(s0 + kt,
                                  vmulq_f32(vpaddq_f32(vpaddq_f32(c00, c01), vpaddq_f32(c02, c03)), vscale));
                        vst1q_f32(s1 + kt,
                                  vmulq_f32(vpaddq_f32(vpaddq_f32(c10, c11), vpaddq_f32(c12, c13)), vscale));
                    }
                    for (; kt < keys; ++kt) {
                        const float *kv = kh + size_t(kt) * dim;
                        s0[kt] = dot(qh0, kv, dim) * scale;
                        s1[kt] = dot(qh1, kv, dim) * scale;
                    }
                    softmaxNeon(s0, keys);
                    softmaxNeon(s1, keys);

                    float *yh0 = out.data() + size_t(h0) * dim;
                    float *yh1 = out.data() + size_t(h1) * dim;
                    int chunk = 0;
                    for (; chunk + 32 <= dim; chunk += 32) {
                        float32x4_t a0 = vdupq_n_f32(0), a1 = a0, a2 = a0, a3 = a0;
                        float32x4_t a4 = a0, a5 = a0, a6 = a0, a7 = a0;
                        float32x4_t b0 = a0, b1 = a0, b2 = a0, b3 = a0;
                        float32x4_t b4 = a0, b5 = a0, b6 = a0, b7 = a0;
                        for (int kt2 = 0; kt2 < keys; ++kt2) {
                            const float *vr = vh + size_t(kt2) * dim + chunk;
                            float32x4_t f0 = vdupq_n_f32(s0[kt2]);
                            float32x4_t f1 = vdupq_n_f32(s1[kt2]);
                            float32x4_t v0 = vld1q_f32(vr + 0);
                            float32x4_t v1 = vld1q_f32(vr + 4);
                            float32x4_t v2 = vld1q_f32(vr + 8);
                            float32x4_t v3 = vld1q_f32(vr + 12);
                            a0 = vfmaq_f32(a0, v0, f0);
                            b0 = vfmaq_f32(b0, v0, f1);
                            a1 = vfmaq_f32(a1, v1, f0);
                            b1 = vfmaq_f32(b1, v1, f1);
                            a2 = vfmaq_f32(a2, v2, f0);
                            b2 = vfmaq_f32(b2, v2, f1);
                            a3 = vfmaq_f32(a3, v3, f0);
                            b3 = vfmaq_f32(b3, v3, f1);
                            float32x4_t v4 = vld1q_f32(vr + 16);
                            float32x4_t v5 = vld1q_f32(vr + 20);
                            float32x4_t v6 = vld1q_f32(vr + 24);
                            float32x4_t v7 = vld1q_f32(vr + 28);
                            a4 = vfmaq_f32(a4, v4, f0);
                            b4 = vfmaq_f32(b4, v4, f1);
                            a5 = vfmaq_f32(a5, v5, f0);
                            b5 = vfmaq_f32(b5, v5, f1);
                            a6 = vfmaq_f32(a6, v6, f0);
                            b6 = vfmaq_f32(b6, v6, f1);
                            a7 = vfmaq_f32(a7, v7, f0);
                            b7 = vfmaq_f32(b7, v7, f1);
                        }
                        vst1q_f32(yh0 + chunk + 0, a0);  vst1q_f32(yh0 + chunk + 4, a1);
                        vst1q_f32(yh0 + chunk + 8, a2);  vst1q_f32(yh0 + chunk + 12, a3);
                        vst1q_f32(yh0 + chunk + 16, a4); vst1q_f32(yh0 + chunk + 20, a5);
                        vst1q_f32(yh0 + chunk + 24, a6); vst1q_f32(yh0 + chunk + 28, a7);
                        vst1q_f32(yh1 + chunk + 0, b0);  vst1q_f32(yh1 + chunk + 4, b1);
                        vst1q_f32(yh1 + chunk + 8, b2);  vst1q_f32(yh1 + chunk + 12, b3);
                        vst1q_f32(yh1 + chunk + 16, b4); vst1q_f32(yh1 + chunk + 20, b5);
                        vst1q_f32(yh1 + chunk + 24, b6); vst1q_f32(yh1 + chunk + 28, b7);
                    }
                    for (; chunk < dim; chunk += 16) {
                        float32x4_t a0 = vdupq_n_f32(0), a1 = a0, a2 = a0, a3 = a0;
                        float32x4_t b0 = a0, b1 = a0, b2 = a0, b3 = a0;
                        for (int kt2 = 0; kt2 < keys; ++kt2) {
                            const float *vr = vh + size_t(kt2) * dim + chunk;
                            float32x4_t f0 = vdupq_n_f32(s0[kt2]);
                            float32x4_t f1 = vdupq_n_f32(s1[kt2]);
                            float32x4_t v0 = vld1q_f32(vr + 0);
                            float32x4_t v1 = vld1q_f32(vr + 4);
                            float32x4_t v2 = vld1q_f32(vr + 8);
                            float32x4_t v3 = vld1q_f32(vr + 12);
                            a0 = vfmaq_f32(a0, v0, f0); b0 = vfmaq_f32(b0, v0, f1);
                            a1 = vfmaq_f32(a1, v1, f0); b1 = vfmaq_f32(b1, v1, f1);
                            a2 = vfmaq_f32(a2, v2, f0); b2 = vfmaq_f32(b2, v2, f1);
                            a3 = vfmaq_f32(a3, v3, f0); b3 = vfmaq_f32(b3, v3, f1);
                        }
                        vst1q_f32(yh0 + chunk + 0, a0); vst1q_f32(yh0 + chunk + 4, a1);
                        vst1q_f32(yh0 + chunk + 8, a2); vst1q_f32(yh0 + chunk + 12, a3);
                        vst1q_f32(yh1 + chunk + 0, b0); vst1q_f32(yh1 + chunk + 4, b1);
                        vst1q_f32(yh1 + chunk + 8, b2); vst1q_f32(yh1 + chunk + 12, b3);
                    }
                }
                return;
            }

            for (int khIdx = khBegin; khIdx < khEnd; ++khIdx) {
                const float *kh = kHeads[khIdx].data();
                const float *vh = vHeads[khIdx].data();
                for (int g = 0; g < groupSize; ++g) {
                    int h = khIdx * groupSize + g;
                    const float *qh = q.data() + size_t(h) * dim;
                    float *sc = scoresBuf.data() + size_t(h) * scoreStride;
                    int kt = 0;
                    for (; kt + 4 <= keys; kt += 4) {
                        const float *k0 = kh + size_t(kt + 0) * dim;
                        const float *k1 = kh + size_t(kt + 1) * dim;
                        const float *k2 = kh + size_t(kt + 2) * dim;
                        const float *k3 = kh + size_t(kt + 3) * dim;
                        float32x4_t c0 = vdupq_n_f32(0), c1 = c0, c2 = c0, c3 = c0;
                        for (int d = 0; d < dim; d += 4) {
                            float32x4_t qd = vld1q_f32(qh + d);
                            c0 = vfmaq_f32(c0, qd, vld1q_f32(k0 + d));
                            c1 = vfmaq_f32(c1, qd, vld1q_f32(k1 + d));
                            c2 = vfmaq_f32(c2, qd, vld1q_f32(k2 + d));
                            c3 = vfmaq_f32(c3, qd, vld1q_f32(k3 + d));
                        }
                        vst1q_f32(sc + kt,
                                  vmulq_f32(vpaddq_f32(vpaddq_f32(c0, c1), vpaddq_f32(c2, c3)), vscale));
                    }
                    for (; kt < keys; ++kt) {
                        sc[kt] = dot(qh, kh + size_t(kt) * dim, dim) * scale;
                    }
                    softmaxNeon(sc, keys);
                    float *yh = out.data() + size_t(h) * dim;
                    if (dim == 128) {
                        for (int half = 0; half < 128; half += 64) {
                            float32x4_t a0 = vdupq_n_f32(0), a1 = a0, a2 = a0, a3 = a0;
                            float32x4_t a4 = a0, a5 = a0, a6 = a0, a7 = a0;
                            float32x4_t b0 = a0, b1 = a0, b2 = a0, b3 = a0;
                            float32x4_t b4 = a0, b5 = a0, b6 = a0, b7 = a0;
                            for (int kt2 = 0; kt2 < keys; ++kt2) {
                                const float *vr = vh + size_t(kt2) * 128 + half;
                                float32x4_t f = vdupq_n_f32(sc[kt2]);
                                a0 = vfmaq_f32(a0, vld1q_f32(vr + 0), f);
                                a1 = vfmaq_f32(a1, vld1q_f32(vr + 4), f);
                                a2 = vfmaq_f32(a2, vld1q_f32(vr + 8), f);
                                a3 = vfmaq_f32(a3, vld1q_f32(vr + 12), f);
                                a4 = vfmaq_f32(a4, vld1q_f32(vr + 16), f);
                                a5 = vfmaq_f32(a5, vld1q_f32(vr + 20), f);
                                a6 = vfmaq_f32(a6, vld1q_f32(vr + 24), f);
                                a7 = vfmaq_f32(a7, vld1q_f32(vr + 28), f);
                                b0 = vfmaq_f32(b0, vld1q_f32(vr + 32), f);
                                b1 = vfmaq_f32(b1, vld1q_f32(vr + 36), f);
                                b2 = vfmaq_f32(b2, vld1q_f32(vr + 40), f);
                                b3 = vfmaq_f32(b3, vld1q_f32(vr + 44), f);
                                b4 = vfmaq_f32(b4, vld1q_f32(vr + 48), f);
                                b5 = vfmaq_f32(b5, vld1q_f32(vr + 52), f);
                                b6 = vfmaq_f32(b6, vld1q_f32(vr + 56), f);
                                b7 = vfmaq_f32(b7, vld1q_f32(vr + 60), f);
                            }
                            vst1q_f32(yh + half + 0, a0);  vst1q_f32(yh + half + 4, a1);
                            vst1q_f32(yh + half + 8, a2);  vst1q_f32(yh + half + 12, a3);
                            vst1q_f32(yh + half + 16, a4); vst1q_f32(yh + half + 20, a5);
                            vst1q_f32(yh + half + 24, a6); vst1q_f32(yh + half + 28, a7);
                            vst1q_f32(yh + half + 32, b0); vst1q_f32(yh + half + 36, b1);
                            vst1q_f32(yh + half + 40, b2); vst1q_f32(yh + half + 44, b3);
                            vst1q_f32(yh + half + 48, b4); vst1q_f32(yh + half + 52, b5);
                            vst1q_f32(yh + half + 56, b6); vst1q_f32(yh + half + 60, b7);
                        }
                    } else {
                        for (int d = 0; d < dim; d += 16) {
                            float32x4_t a0 = vdupq_n_f32(0), a1 = a0, a2 = a0, a3 = a0;
                            for (int kt2 = 0; kt2 < keys; ++kt2) {
                                const float *vr = vh + size_t(kt2) * dim + d;
                                float32x4_t f = vdupq_n_f32(sc[kt2]);
                                a0 = vfmaq_f32(a0, vld1q_f32(vr + 0), f);
                                a1 = vfmaq_f32(a1, vld1q_f32(vr + 4), f);
                                a2 = vfmaq_f32(a2, vld1q_f32(vr + 8), f);
                                a3 = vfmaq_f32(a3, vld1q_f32(vr + 12), f);
                            }
                            vst1q_f32(yh + d + 0, a0);
                            vst1q_f32(yh + d + 4, a1);
                            vst1q_f32(yh + d + 8, a2);
                            vst1q_f32(yh + d + 12, a3);
                        }
                    }
                }
            }
        };

        if (keys >= 8) {
            workers.parallel(kvHeads, runKvRange);
        } else {
            runKvRange(0, kvHeads);
        }
    }

    Vec mel(const Vec &pcm);
    Vec subsample(Vec x);
    Vec encode(Vec x);
    vector<int> decode(const Vec &encoder);

    void feedForward(Vec &x, const string &normName, const string &prefix, int width, float scale) {
        auto input = norm(x, normName, width);
        auto &gateEntry = tensors.at(prefix + ".gate_proj.weight");
        Vec gate, up;
        if (gateEntry.type == 3 || gateEntry.type == 4) {
            int rows = int(input.size() / width);
            auto qIn = quantizeInput(input, width, gateEntry.type == 3);
            gate = linearFromQuantized(qIn, rows, gateEntry.type, prefix + ".gate_proj", width, 3 * width);
            up = linearFromQuantized(qIn, rows, gateEntry.type, prefix + ".up_proj", width, 3 * width);
        } else {
            gate = linear(input, prefix + ".gate_proj", width, 3 * width);
            up = linear(input, prefix + ".up_proj", width, 3 * width);
        }
        int total = int(gate.size());
        auto applySiluMul = [&](int a, int b) {
            int i = a;
            for (; i + 4 <= b; i += 4) {
                float32x4_t g = vld1q_f32(gate.data() + i);
                float32x4_t u = vld1q_f32(up.data() + i);
                vst1q_f32(gate.data() + i, vmulq_f32(vsilu_f32(g), u));
            }
            for (; i < b; ++i) {
                gate[i] = silu(gate[i]) * up[i];
            }
        };
        if (total >= 16384) {
            workers.parallel(total / 4, [&](int a, int b) { applySiluMul(a * 4, b * 4); });
            applySiluMul((total / 4) * 4, total);
        } else {
            applySiluMul(0, total);
        }
        residual(x, linear(gate, prefix + ".down_proj", 3 * width, width), scale);
    }

  public:
    Model(const char *path) : file(path) {
        uint32_t version, count;
        memcpy(&version, file.data + 4, sizeof(version));
        memcpy(&count, file.data + 8, sizeof(count));
        require(!memcmp(file.data, "CNRD", 4) && version == 1 && count == 906);
        for (uint32_t i = 0; i < count; i++) {
            Entry e;
            memcpy(&e, file.data + 256 + sizeof(Entry) * i, sizeof(Entry));
            require(e.offset <= bytes && e.size <= bytes - e.offset && e.scale <= bytes &&
                    e.scaleBytes <= bytes - e.scale);
            require(e.name[63] == 0 && e.offset % 64 == 0 && e.scale % 64 == 0);
            tensors.emplace(e.name, e);
        }
    }
    vector<int> run(const Vec &pcm) {
        return decode(encode(subsample(mel(pcm))));
    }
};

// 25 ms symmetric Hann window centered at 10 ms intervals, 512-point FFT.
Vec Model::mel(const Vec &pcm) {
    int frames = int(pcm.size() / 160);
    Vec x(frames * 128);
    auto filters = floats("mel_filters", 128 * 257);
    float window[400];
    for (int i = 0; i < 400; i++) {
        window[i] = .5f - .5f * cosf(2 * M_PI * i / 399);
    }
    complex<float> roots[256];
    for (int i = 0; i < 256; i++) {
        roots[i] = polar(1.f, float(-2 * M_PI * i / 512));
    }
    workers.parallel(frames, [&](int start, int end) {
        for (int t = start; t < end; t++) {
            complex<float> a[512]{};
            for (int i = 0; i < 400; ++i) {
                int at = t * 160 + i - 200;
                if (at >= 0 && at < int(pcm.size())) {
                    int rev = 0;
                    for (int k = i + 56, b = 0; b < 9; b++, k >>= 1) {
                        rev = rev * 2 + (k & 1);
                    }
                    a[rev] = window[i] * (pcm[at] - (at ? .97f * pcm[at - 1] : 0));
                }
            }
            for (int h = 1; h < 512; h *= 2) {
                for (int j = 0; j < 512; j += 2 * h) {
                    for (int k = 0; k < h; k++) {
                        auto v = a[j + k + h] * roots[k * 256 / h];
                        a[j + k + h] = a[j + k] - v;
                        a[j + k] += v;
                    }
                }
            }
            float power[257];
            for (int i = 0; i < 257; ++i) {
                power[i] = std::norm(a[i]);
            }
            for (int i = 0; i < 128; ++i) {
                const float *f = filters + i * 257;
                x[128 * t + i] = logf(dot(power, f, 256) + power[256] * f[256] + 0x1p-24f);
            }
        }
    });
    for (int j = 0; j < 128; ++j) {
        double mean = 0, var = 0;
        for (int t = 0; t < frames; ++t) {
            mean += x[t * 128 + j];
        }
        mean /= frames;
        for (int t = 0; t < frames; ++t) {
            double delta = x[t * 128 + j] - mean;
            var += delta * delta;
        }
        float inv = 1 / (sqrt(var / (frames - 1)) + 1e-5);
        for (int t = 0; t < frames; ++t) {
            x[t * 128 + j] = (x[t * 128 + j] - mean) * inv;
        }
    }
    return x;
}

Vec Model::subsample(Vec x) {
    int frames = int(x.size() / 128), freq = 128;
    const string prefix = "enc.subsampler.layers.";
    float wT[9 * 256];
    for (int layer : {0, 2, 5}) {
        auto p = prefix + to_string(layer);
        auto w = floats(p + ".weight", 256 * 9), bias = floats(p + ".bias", 256);
        // Transpose 256x9 kernel to 9x256 so NEON accumulates contiguously across channels.
        for (int d = 0; d < 256; ++d) {
            for (int k = 0; k < 9; ++k) {
                wT[k * 256 + d] = w[d * 9 + k];
            }
        }
        int rows = (frames + 1) / 2;
        int outFreq = freq / 2;
        Vec y(size_t(rows) * outFreq * 256);
        workers.parallel(rows, [&](int start, int end) {
            for (int t = start; t < end; ++t) {
                for (int j = 0; j < outFreq; ++j) {
                    float *row = y.data() + (size_t(t) * outFreq + j) * 256;
                    if (layer == 0) {
                        for (int d = 0; d < 256; d += 16) {
                            float32x4_t a0 = vld1q_f32(bias + d + 0);
                            float32x4_t a1 = vld1q_f32(bias + d + 4);
                            float32x4_t a2 = vld1q_f32(bias + d + 8);
                            float32x4_t a3 = vld1q_f32(bias + d + 12);
                            for (int k = 0; k < 9; ++k) {
                                int r = 2 * t + k / 3 - 1, c = 2 * j + k % 3 - 1;
                                if (r < 0 || r >= frames || c < 0 || c >= freq) {
                                    continue;
                                }
                                float xv = x[r * freq + c];
                                const float *wk = wT + k * 256 + d;
                                a0 = vfmaq_n_f32(a0, vld1q_f32(wk + 0), xv);
                                a1 = vfmaq_n_f32(a1, vld1q_f32(wk + 4), xv);
                                a2 = vfmaq_n_f32(a2, vld1q_f32(wk + 8), xv);
                                a3 = vfmaq_n_f32(a3, vld1q_f32(wk + 12), xv);
                            }
                            // Fuse SiLU directly into layer 0 output to avoid a 115 MB extra pass.
                            vst1q_f32(row + d + 0, vsilu_f32(a0));
                            vst1q_f32(row + d + 4, vsilu_f32(a1));
                            vst1q_f32(row + d + 8, vsilu_f32(a2));
                            vst1q_f32(row + d + 12, vsilu_f32(a3));
                        }
                    } else {
                        for (int d = 0; d < 256; d += 16) {
                            float32x4_t a0 = vld1q_f32(bias + d + 0);
                            float32x4_t a1 = vld1q_f32(bias + d + 4);
                            float32x4_t a2 = vld1q_f32(bias + d + 8);
                            float32x4_t a3 = vld1q_f32(bias + d + 12);
                            for (int k = 0; k < 9; ++k) {
                                int r = 2 * t + k / 3 - 1, c = 2 * j + k % 3 - 1;
                                if (r < 0 || r >= frames || c < 0 || c >= freq) {
                                    continue;
                                }
                                const float *xr = x.data() + size_t(r * freq + c) * 256 + d;
                                const float *wk = wT + k * 256 + d;
                                a0 = vfmaq_f32(a0, vld1q_f32(xr + 0), vld1q_f32(wk + 0));
                                a1 = vfmaq_f32(a1, vld1q_f32(xr + 4), vld1q_f32(wk + 4));
                                a2 = vfmaq_f32(a2, vld1q_f32(xr + 8), vld1q_f32(wk + 8));
                                a3 = vfmaq_f32(a3, vld1q_f32(xr + 12), vld1q_f32(wk + 12));
                            }
                            vst1q_f32(row + d + 0, a0);
                            vst1q_f32(row + d + 4, a1);
                            vst1q_f32(row + d + 8, a2);
                            vst1q_f32(row + d + 12, a3);
                        }
                    }
                }
            }
        });
        if (layer != 0) {
            y = linear(y, prefix + to_string(layer + 1), 256, 256);
            int total = int(y.size());
            workers.parallel(total / 4, [&](int a, int b) {
                for (int i = a * 4; i < b * 4; i += 4) {
                    vst1q_f32(y.data() + i, vsilu_f32(vld1q_f32(y.data() + i)));
                }
            });
            for (int i = (total / 4) * 4; i < total; ++i) {
                y[i] = silu(y[i]);
            }
        }
        frames = rows;
        freq = outFreq;
        x = std::move(y);
    }
    // Restore the channel-major order used by the trained projection.
    Vec flat(x.size());
    for (int t = 0; t < frames; t++) {
        for (int d = 0; d < 256; d++) {
            for (int j = 0; j < 16; j++) {
                flat[(t * 256 + d) * 16 + j] = x[(t * 16 + j) * 256 + d];
            }
        }
    }
    return linear(flat, "enc.subsampler.linear", 4096, 768);
}

Vec Model::encode(Vec x) {
    int frames = int(x.size() / 768);
    vector<float> dwWeightT(9 * 768);
    float bnOffset[768];
    for (int i = 0; i < 24; ++i) {
        string p = "enc.layers." + to_string(i) + ".";
        feedForward(x, p + "norm_feed_forward1", p + "feed_forward1", 768, .5f);
        auto a = p + "self_attn.";
        auto input = norm(x, p + "norm_self_att", 768);
        auto qIn = quantizeInput(input, 768, true);
        auto q = norm(linearFromQuantized(qIn, frames, 3, a + "q_proj", 768, 768), a + "q_norm", 96);
        auto k = norm(linearFromQuantized(qIn, frames, 3, a + "k_proj", 768, 768), a + "k_norm", 96);
        auto v = linearFromQuantized(qIn, frames, 3, a + "v_proj", 768, 768);
        rotary(q, 8, 96, 0);
        rotary(k, 8, 96, 0);
        residual(x, linear(encoderAttention(q, k, v, 96), a + "o_proj", 768, 768));

        auto c = p + "conv.";
        auto pair = linear(norm(x, p + "norm_conv", 768), c + "pointwise_conv1.linear", 768, 1536);
        Vec glu(x.size()), conv(x.size());
        workers.parallel(frames, [&](int tBegin, int tEnd) {
            for (int t = tBegin; t < tEnd; ++t) {
                const float *srcA = pair.data() + size_t(t) * 1536;
                const float *srcB = srcA + 768;
                float *dst = glu.data() + size_t(t) * 768;
                for (int d = 0; d < 768; d += 16) {
                    vst1q_f32(dst + d + 0, vmulq_f32(vld1q_f32(srcA + d + 0), vsigmoid_f32(vld1q_f32(srcB + d + 0))));
                    vst1q_f32(dst + d + 4, vmulq_f32(vld1q_f32(srcA + d + 4), vsigmoid_f32(vld1q_f32(srcB + d + 4))));
                    vst1q_f32(dst + d + 8, vmulq_f32(vld1q_f32(srcA + d + 8), vsigmoid_f32(vld1q_f32(srcB + d + 8))));
                    vst1q_f32(dst + d + 12, vmulq_f32(vld1q_f32(srcA + d + 12), vsigmoid_f32(vld1q_f32(srcB + d + 12))));
                }
            }
        });
        auto weight = floats(c + "depthwise_conv.weight", 768 * 9),
             bias = floats(c + "depthwise_conv.bias", 768);
        auto mean = floats(c + "norm.running_mean", 768), var = floats(c + "norm.running_var", 768);
        auto gain = floats(c + "norm.weight", 768), shift = floats(c + "norm.bias", 768);
        // Pre-fold BatchNorm into a transposed 9x768 kernel + bias offset for contiguous NEON.
        for (int d = 0; d < 768; ++d) {
            float sc = gain[d] / sqrtf(var[d] + 1e-5f);
            bnOffset[d] = (bias[d] - mean[d]) * sc + shift[d];
            for (int j = 0; j < 9; ++j) {
                dwWeightT[j * 768 + d] = weight[d * 9 + j] * sc;
            }
        }
        workers.parallel(frames, [&](int tBegin, int tEnd) {
            for (int t = tBegin; t < tEnd; ++t) {
                int jStart = max(0, 4 - t);
                int jEnd = min(9, frames + 4 - t);
                float *dst = conv.data() + size_t(t) * 768;
                for (int d = 0; d < 768; d += 16) {
                    float32x4_t z0 = vld1q_f32(bnOffset + d + 0);
                    float32x4_t z1 = vld1q_f32(bnOffset + d + 4);
                    float32x4_t z2 = vld1q_f32(bnOffset + d + 8);
                    float32x4_t z3 = vld1q_f32(bnOffset + d + 12);
                    for (int j = jStart; j < jEnd; ++j) {
                        const float *gr = glu.data() + size_t(t + j - 4) * 768 + d;
                        const float *wr = dwWeightT.data() + j * 768 + d;
                        z0 = vfmaq_f32(z0, vld1q_f32(gr + 0), vld1q_f32(wr + 0));
                        z1 = vfmaq_f32(z1, vld1q_f32(gr + 4), vld1q_f32(wr + 4));
                        z2 = vfmaq_f32(z2, vld1q_f32(gr + 8), vld1q_f32(wr + 8));
                        z3 = vfmaq_f32(z3, vld1q_f32(gr + 12), vld1q_f32(wr + 12));
                    }
                    vst1q_f32(dst + d + 0, vsilu_f32(z0));
                    vst1q_f32(dst + d + 4, vsilu_f32(z1));
                    vst1q_f32(dst + d + 8, vsilu_f32(z2));
                    vst1q_f32(dst + d + 12, vsilu_f32(z3));
                }
            }
        });
        residual(x, linear(conv, c + "pointwise_conv2.linear", 768, 768));
        feedForward(x, p + "norm_feed_forward2", p + "feed_forward2", 768, .5f);
    }
    return linear(norm(x, "enc.out_norm", 768), "proj.linear", 768, 1024);
}

vector<int> Model::decode(const Vec &encoder) {
    struct Cache {
        Vec key[4], value[4];
        Vec crossKey[8], crossValue[8];
    };
    Cache cache[4];
    int encFrames = int(encoder.size() / 1024);
    auto encQuant = quantizeInput(encoder, 1024, false);
    for (int i = 0; i < 4; i++) {
        string p = "dec.layers." + to_string(i) + ".encoder_attn.";
        auto ck = norm(linearFromQuantized(encQuant, encFrames, 4, p + "k_proj", 1024, 1024), p + "k_norm", 128);
        auto cv = linearFromQuantized(encQuant, encFrames, 4, p + "v_proj", 1024, 1024);
        for (int h = 0; h < 8; ++h) {
            cache[i].crossKey[h].resize(size_t(encFrames) * 128);
            cache[i].crossValue[h].resize(size_t(encFrames) * 128);
            for (int t = 0; t < encFrames; ++t) {
                memcpy(cache[i].crossKey[h].data() + size_t(t) * 128,
                       ck.data() + (size_t(t) * 8 + h) * 128, 128 * sizeof(float));
                memcpy(cache[i].crossValue[h].data() + size_t(t) * 128,
                       cv.data() + (size_t(t) * 8 + h) * 128, 128 * sizeof(float));
            }
        }
        for (int h = 0; h < 4; ++h) {
            cache[i].key[h].reserve(512 * 128);
            cache[i].value[h].reserve(512 * 128);
        }
    }
    auto &embed = tensors.at("dec.embed_tokens");
    require(embed.type == 2 && embed.size == 16384 * 1024 && embed.scaleBytes == 16384 * 4);
    auto scales = reinterpret_cast<const float *>(file.data + embed.scale);
    // Leading space, context, transcript, punctuation, verbatim, auto language.
    constexpr int prompt[] = {13764, 7, 4, 5, 221, 21};
    // Hoist per-step decoder attention buffers outside the autoregressive loop (padded to 64 B).
    int scoreStride = ((max(512, encFrames) + 15) / 16) * 16;
    Vec attnOut(1024);
    Vec attnScores(size_t(8) * scoreStride);
    vector<int> result;
    int token = 0;
    for (int pos = 0; pos < 512; ++pos) {
        if (pos < 6) {
            token = prompt[pos];
        }
        Vec x(1024);
        for (int d = 0; d < 1024; ++d) {
            x[d] = (file.data[embed.offset + token * 1024 + d] - 128) * scales[token];
        }
        for (int i = 0; i < 4; ++i) {
            auto &kv = cache[i];
            string p = "dec.layers." + to_string(i) + ".";
            auto a = p + "self_attn.";
            auto input = norm(x, p + "input_layernorm", 1024);
            auto qIn = quantizeInput(input, 1024, false);
            auto q = norm(linearFromQuantized(qIn, 1, 4, a + "q_proj", 1024, 1024), a + "q_norm", 128);
            auto k = norm(linearFromQuantized(qIn, 1, 4, a + "k_proj", 1024, 512), a + "k_norm", 128);
            auto v = linearFromQuantized(qIn, 1, 4, a + "v_proj", 1024, 512);
            rotary(q, 8, 128, pos);
            rotary(k, 4, 128, pos);
            for (int h = 0; h < 4; ++h) {
                kv.key[h].insert(kv.key[h].end(), k.begin() + h * 128, k.begin() + (h + 1) * 128);
                kv.value[h].insert(kv.value[h].end(), v.begin() + h * 128, v.begin() + (h + 1) * 128);
            }
            decoderAttention(q, kv.key, kv.value, 128, 4, attnOut, attnScores, scoreStride);
            residual(x, linear(attnOut, a + "o_proj", 1024, 1024));
            a = p + "encoder_attn.";
            input = norm(x, p + "post_attention_layernorm", 1024);
            q = norm(linear(input, a + "q_proj", 1024, 1024), a + "q_norm", 128);
            decoderAttention(q, kv.crossKey, kv.crossValue, 128, 8, attnOut, attnScores, scoreStride);
            residual(x, linear(attnOut, a + "o_proj", 1024, 1024));
            feedForward(x, p + "final_layernorm", p + "mlp", 1024, 1);
        }
        if (pos < 5) {
            continue;
        }
        auto logits = linear(norm(x, "dec.norm", 1024), "dec.proj_out", 1024, 16384);
        token = int(max_element(logits.begin(), logits.end()) - logits.begin());
        if (token == 3 || token == 1) {
            break;
        }
        result.push_back(token);
    }
    return result;
}

Model *open(const char *path) {
    return new Model(path);
}

void close(Model *model) {
    delete model;
}

std::vector<int> transcribe(Model *model, const std::vector<float> &pcm) {
    if (!model) {
        throw std::invalid_argument("Redux model handle is closed.");
    }
    if (pcm.size() < 320 || std::all_of(pcm.begin(), pcm.end(), [](float x) { return x == 0; })) {
        return {};
    }
    if (pcm.size() > 35 * 16000) {
        throw std::invalid_argument("Redux expects at most 35 seconds per chunk.");
    }
    return model->run(pcm);
}

std::vector<int> transcribe(const char *path, const std::vector<float> &pcm) {
    if (pcm.size() < 320 || std::all_of(pcm.begin(), pcm.end(), [](float x) { return x == 0; })) {
        return {};
    }
    if (pcm.size() > 35 * 16000) {
        throw std::invalid_argument("Redux expects at most 35 seconds per chunk.");
    }
    return Model(path).run(pcm);
}
} // namespace redux
