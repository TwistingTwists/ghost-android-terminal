// CPU inference for d-s-b/cohere-nano-redux-1.58bit (CNRD v1).
// Rows are frames or tokens. All activations except the matmul inputs are float.
#include "redux.h"
#include <algorithm>
#include <arm_neon.h>
#include <cmath>
#include <complex>
#include <condition_variable>
#include <cstring>
#include <fcntl.h>
#include <functional>
#include <mutex>
#include <stdexcept>
#include <string>
#include <sys/mman.h>
#include <sys/stat.h>
#include <thread>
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
        int fd = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            throw runtime_error("Cannot open Cohere Nano Redux.");
        }
        struct stat st{};
        void *p = MAP_FAILED;
        if (!fstat(fd, &st) && st.st_size == bytes) {
            p = mmap(nullptr, bytes, PROT_READ, MAP_PRIVATE, fd, 0);
        }
        close(fd);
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

// Keep the workers alive for all the projections in one chunk.
class Workers {
    mutex mu;
    condition_variable ready, done;
    function<void(int)> task;
    int generation = 0, pending = 0;
    bool stop = false;
    vector<thread> threads;

    void worker(int id) {
        unique_lock<mutex> lock(mu);
        int seen = 0;
        for (;;) {
            ready.wait(lock, [&] { return stop || generation != seen; });
            if (stop) {
                return;
            }
            seen = generation;
            lock.unlock();
            task(id);
            lock.lock();
            if (--pending == 0) {
                done.notify_one();
            }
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
    ~Workers() {
        {
            lock_guard<mutex> lock(mu);
            stop = true;
        }
        ready.notify_all();
        for (auto &t : threads) {
            t.join();
        }
    }
    template <class F> void parallel(int n, F f) {
        int count = int(threads.size()) + 1;
        {
            lock_guard<mutex> lock(mu);
            task = [&](int id) { f(n * id / count, n * (id + 1) / count); };
            pending = count - 1;
            ++generation;
        }
        ready.notify_all();
        task(0);
        unique_lock<mutex> lock(mu);
        done.wait(lock, [&] { return pending == 0; });
        task = nullptr;
    }
};

float dot(const float *a, const float *b, int n) {
    float32x4_t s = vdupq_n_f32(0);
    for (int i = 0; i < n; i += 4) {
        s = vfmaq_f32(s, vld1q_f32(a + i), vld1q_f32(b + i));
    }
    return vaddvq_f32(s);
}
float silu(float x) {
    return x / (1.f + expf(-x));
}
void residual(Vec &x, const Vec &y, float scale = 1) {
    require(x.size() == y.size());
    for (size_t i = 0; i < x.size(); i++) {
        x[i] += scale * y[i];
    }
}

// Each group of 128 weights is packed low bits first. Arrange the input
// once in the same lane order so packed weights can stay in registers.
struct Group {
    int8x16_t lane[8];
    float scale;
    void quantize(const float *x, bool ternary) {
        float peak = 1e-10f;
        for (int i = 0; i < 128; ++i) {
            peak = max(peak, abs(x[i]));
        }
        scale = peak / 127;
        int8_t q[128];
        for (int i = 0; i < 128; ++i) {
            q[i] = static_cast<int8_t>(roundf(x[i] / scale));
        }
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
void packedLinear(const uint8_t *w, const __fp16 *scales, const Group *input, float *out, int rows,
                  int cols, int groups, int begin, int end) {
    constexpr int pack = ternary ? 4 : 2;
    constexpr int bits = 8 / pack;
    for (int o = begin; o < end; ++o) {
        for (int g = 0; g < groups; ++g) {
            int idx = o * groups + g;
            int8x16_t weight[8];
            for (int k = 0; k < 8 / pack; ++k) {
                auto p = vld1q_u8(w + idx * (128 / pack) + 16 * k);
                for (int b = 0; b < pack; ++b) {
                    auto code = vandq_u8(p, vdupq_n_u8((1 << bits) - 1));
                    weight[k * pack + b] =
                        vreinterpretq_s8_u8(vsubq_u8(code, vdupq_n_u8(ternary ? 1 : 8)));
                    p = vshrq_n_u8(p, bits);
                }
            }
            float scale = scales[idx];
            for (int t = 0; t < rows; ++t) {
                const auto &a = input[t * groups + g];
                auto acc = vdupq_n_s32(0);
                for (int k = 0; k < 8; ++k) {
                    acc = vdotq_s32(acc, weight[k], a.lane[k]);
                }
                out[t * cols + o] += vaddvq_s32(acc) * (scale * a.scale);
            }
        }
    }
}

class Model {
    Mapping file;
    unordered_map<string, Entry> tensors;
    Workers workers;
    const float *floats(const string &name, size_t n) const {
        auto &e = tensors.at(name);
        require(e.type == 0 && e.size == 4 * n);
        return reinterpret_cast<const float *>(file.data + e.offset);
    }
    Vec linear(const Vec &x, const string &name, int in, int out) {
        auto &e = tensors.at(name == "dec.proj_out" ? name : name + ".weight");
        require(e.dim[0] == uint32_t(out) && e.dim[1] == uint32_t(in) && x.size() % in == 0);
        int rows = int(x.size() / in);
        Vec y(rows * out);
        if (tensors.count(name + ".bias")) {
            auto bias = floats(name + ".bias", out);
            for (int t = 0; t < rows; ++t) {
                copy_n(bias, out, y.data() + t * out);
            }
        }
        if (e.type == 0) {
            const auto *w = floats(name + ".weight", out * in);
            workers.parallel(rows, [&](int a, int b) {
                for (int t = a; t < b; ++t) {
                    for (int o = 0; o < out; ++o) {
                        y[t * out + o] += dot(x.data() + t * in, w + o * in, in);
                    }
                }
            });
        } else {
            int ng = in / 128;
            require((e.type == 3 || e.type == 4) && e.size == size_t(out * in / (e.type == 3 ? 4 : 2)) &&
                    e.scaleBytes == size_t(2 * out * ng));
            auto scales = reinterpret_cast<const __fp16 *>(file.data + e.scale);
            vector<Group> input(rows * ng);
            for (int i = 0; i < rows * ng; ++i) {
                input[i].quantize(x.data() + i * 128, e.type == 3);
            }
            workers.parallel(out, [&](int a, int b) {
                auto kernel = e.type == 3 ? packedLinear<true> : packedLinear<false>;
                kernel(file.data + e.offset, scales, input.data(), y.data(), rows, out, ng, a, b);
            });
        }
        return y;
    }

    Vec norm(Vec x, const string &name, int width) {
        auto w = floats(name + ".weight", width);
        for (size_t i = 0; i < x.size(); i += width) {
            float *row = x.data() + i;
            float scale = 1 / sqrtf(dot(row, row, width) / width + eps);
            for (int j = 0; j < width; j++) {
                row[j] *= scale * w[j];
            }
        }
        return x;
    }

    Vec mel(const Vec &pcm);
    Vec subsample(Vec x);
    Vec encode(Vec x);
    vector<int> decode(const Vec &encoder);

    void feedForward(Vec &x, const string &normName, const string &prefix, int width, float scale) {
        auto input = norm(x, normName, width);
        auto gate = linear(input, prefix + ".gate_proj", width, 3 * width);
        auto up = linear(input, prefix + ".up_proj", width, 3 * width);
        for (size_t i = 0; i < gate.size(); i++) {
            gate[i] = silu(gate[i]) * up[i];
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
    for (int layer : {0, 2, 5}) {
        auto p = prefix + to_string(layer);
        auto w = floats(p + ".weight", 256 * 9), bias = floats(p + ".bias", 256);
        int rows = (frames + 1) / 2;
        Vec y(rows * (freq / 2) * 256);
        workers.parallel(rows, [&](int start, int end) {
            for (int t = start; t < end; ++t) {
                for (int j = 0; j < freq / 2; ++j) {
                    float *row = y.data() + (t * (freq / 2) + j) * 256;
                    copy_n(bias, 256, row);
                    for (int k = 0; k < 9; ++k) {
                        int r = 2 * t + k / 3 - 1, c = 2 * j + k % 3 - 1;
                        if (r < 0 || r >= frames || c < 0 || c >= freq) {
                            continue;
                        }
                        int i = r * freq + c;
                        if (layer == 0) {
                            for (int d = 0; d < 256; ++d) {
                                row[d] += x[i] * w[d * 9 + k];
                            }
                        } else {
                            for (int d = 0; d < 256; ++d) {
                                row[d] += x[i * 256 + d] * w[d * 9 + k];
                            }
                        }
                    }
                }
            }
        });
        if (layer != 0) {
            y = linear(y, prefix + to_string(layer + 1), 256, 256);
        }
        for (float &v : y) {
            v = silu(v);
        }
        frames = rows;
        freq /= 2;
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

void rotary(Vec &x, int heads, int dim, int pos) {
    int rows = int(x.size()) / (dim * heads);
    for (int j = 0; j < dim / 2; ++j) {
        float omega = powf(10000.f, -2.f * j / dim);
        for (int t = 0; t < rows; ++t) {
            float angle = (pos + t) * omega, c = cosf(angle), s = sinf(angle);
            for (int h = 0; h < heads; ++h) {
                float *a = x.data() + (t * heads + h) * dim + j;
                float b = a[dim / 2];
                a[dim / 2] = b * c + *a * s;
                *a = *a * c - b * s;
            }
        }
    }
}

// Eight query heads. Decoder self-attention shares each KV head across two queries.
Vec attention(const Vec &q, const Vec &k, const Vec &v, int dim, int kvHeads) {
    int keys = int(k.size()) / (dim * kvHeads);
    require(keys > 0 && k.size() == v.size());
    Vec y(q.size()), scores(keys);
    float scale = 1 / sqrtf(dim);
    for (size_t i = 0; i < q.size(); i += dim) {
        int head = (i / dim % 8) * kvHeads / 8;
        for (int t = 0; t < keys; ++t) {
            scores[t] = dot(q.data() + i, k.data() + (t * kvHeads + head) * dim, dim) * scale;
        }
        float peak = *max_element(scores.begin(), scores.end()), sum = 0;
        for (float &s : scores) {
            s = expf(s - peak);
            sum += s;
        }
        for (int t = 0; t < keys; ++t) {
            auto row = v.data() + (t * kvHeads + head) * dim;
            float factor = scores[t] / sum;
            for (int j = 0; j < dim; ++j) {
                y[i + j] += factor * row[j];
            }
        }
    }
    return y;
}

Vec Model::encode(Vec x) {
    int frames = int(x.size() / 768);
    for (int i = 0; i < 24; ++i) {
        string p = "enc.layers." + to_string(i) + ".";
        feedForward(x, p + "norm_feed_forward1", p + "feed_forward1", 768, .5f);
        auto a = p + "self_attn.";
        auto input = norm(x, p + "norm_self_att", 768);
        auto q = norm(linear(input, a + "q_proj", 768, 768), a + "q_norm", 96);
        auto k = norm(linear(input, a + "k_proj", 768, 768), a + "k_norm", 96);
        auto v = linear(input, a + "v_proj", 768, 768);
        rotary(q, 8, 96, 0);
        rotary(k, 8, 96, 0);
        residual(x, linear(attention(q, k, v, 96, 8), a + "o_proj", 768, 768));

        auto c = p + "conv.";
        auto pair = linear(norm(x, p + "norm_conv", 768), c + "pointwise_conv1.linear", 768, 1536);
        Vec glu(x.size()), conv(x.size());
        for (int t = 0; t < frames; ++t) {
            for (int d = 0; d < 768; d++) {
                int j = t * 1536 + d;
                glu[t * 768 + d] = pair[j] / (1 + expf(-pair[j + 768]));
            }
        }
        auto weight = floats(c + "depthwise_conv.weight", 768 * 9),
             bias = floats(c + "depthwise_conv.bias", 768);
        auto mean = floats(c + "norm.running_mean", 768), var = floats(c + "norm.running_var", 768);
        auto gain = floats(c + "norm.weight", 768), shift = floats(c + "norm.bias", 768);
        for (int d = 0; d < 768; ++d) {
            float scale = gain[d] / sqrtf(var[d] + 1e-5f);
            for (int t = 0; t < frames; ++t) {
                float z = bias[d];
                for (int j = max(0, 4 - t); j < min(9, frames + 4 - t); j++) {
                    z += glu[(t + j - 4) * 768 + d] * weight[d * 9 + j];
                }
                conv[t * 768 + d] = silu((z - mean[d]) * scale + shift[d]);
            }
        }
        residual(x, linear(conv, c + "pointwise_conv2.linear", 768, 768));
        feedForward(x, p + "norm_feed_forward2", p + "feed_forward2", 768, .5f);
    }
    return linear(norm(x, "enc.out_norm", 768), "proj.linear", 768, 1024);
}

vector<int> Model::decode(const Vec &encoder) {
    struct Cache {
        Vec key, value, crossKey, crossValue;
    };
    Cache cache[4];
    for (int i = 0; i < 4; i++) {
        string p = "dec.layers." + to_string(i) + ".encoder_attn.";
        cache[i].crossKey = norm(linear(encoder, p + "k_proj", 1024, 1024), p + "k_norm", 128);
        cache[i].crossValue = linear(encoder, p + "v_proj", 1024, 1024);
    }
    auto &embed = tensors.at("dec.embed_tokens");
    require(embed.type == 2 && embed.size == 16384 * 1024 && embed.scaleBytes == 16384 * 4);
    auto scales = reinterpret_cast<const float *>(file.data + embed.scale);
    // Leading space, context, transcript, punctuation, verbatim, auto language.
    constexpr int prompt[] = {13764, 7, 4, 5, 221, 21};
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
            auto q = norm(linear(input, a + "q_proj", 1024, 1024), a + "q_norm", 128);
            auto k = norm(linear(input, a + "k_proj", 1024, 512), a + "k_norm", 128);
            auto v = linear(input, a + "v_proj", 1024, 512);
            rotary(q, 8, 128, pos);
            rotary(k, 4, 128, pos);
            kv.key.insert(kv.key.end(), k.begin(), k.end());
            kv.value.insert(kv.value.end(), v.begin(), v.end());
            residual(x, linear(attention(q, kv.key, kv.value, 128, 4), a + "o_proj", 1024, 1024));
            a = p + "encoder_attn.";
            input = norm(x, p + "post_attention_layernorm", 1024);
            q = norm(linear(input, a + "q_proj", 1024, 1024), a + "q_norm", 128);
            residual(x,
                     linear(attention(q, kv.crossKey, kv.crossValue, 128, 8), a + "o_proj", 1024, 1024));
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
} // namespace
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
