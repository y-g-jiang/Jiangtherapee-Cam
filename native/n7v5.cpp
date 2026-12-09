#include <android/bitmap.h>
#include <android/log.h>
#include <fcntl.h>
#include <jni.h>
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <future>
#include <mutex>
#include <optional>
#include <vector>

#include "n7_preview.hpp"
#include "vivo_aihdr/brpx.hpp"
#include "n7_dng_raster.hpp"
#include "n7_render.hpp"

namespace {
using aihdr::Brpx;
using aihdr::Clock;
using aihdr::require;
using Buffer = Brpx::Buffer;
using U = uint32_t;
constexpr U MaxFrames = 20, Cells = 320, FrameCells = Cells + 8, Halo = 32;
constexpr U Core = 2 * (Cells - 2 * Halo);
constexpr float Floor = 1e-6f;

struct alignas(16) U4 { U x, y, z, w; };
struct alignas(16) I4 { int x, y, z, w; };
struct alignas(16) F4 { float x, y, z, w; };
struct Lowpass { U4 image; I4 region, hregion; U4 rawWindow; };
struct Inputs {
    U4 image, flowGrid, window, query;
    I4 expected;
    U4 order, rawWindow;
};
struct FrameParameters { F4 alpha, beta, model0, model2; };
struct Unfold { U4 image, flowGrid, query, origin, cfa, rawWindow; };
struct FillUp { U4 fine, coarse; F4 scale; };
struct Norm { U4 dims, image, query, map, cfa, order; F4 alpha, beta, white; U4 rawWindow; };
struct Finish { U4 dimensions, crop; F4 noise, white; };
struct Position { float x, y; };
struct Rect { U x, y, w, h; };
struct Flow {
    std::vector<Position> shifts;
    std::vector<float> reliability;
    std::vector<uint8_t> accepted;
    std::array<std::array<float, 6>, MaxFrames> affine{};
    float maxDisplacement = 0;
};

class Mapping {
public:
    Mapping(const std::string& name, size_t bytes) : bytes(bytes) {
        const int fd = open(name.c_str(), O_RDONLY | O_CLOEXEC);
        require(fd >= 0, "Cannot open " + name);
        struct stat info{};
        if (fstat(fd, &info) == 0 && size_t(info.st_size) == bytes)
            data = mmap(nullptr, bytes, PROT_READ, MAP_PRIVATE, fd, 0);
        close(fd);
        require(data != MAP_FAILED, "Cannot map " + name);
    }
    ~Mapping() { munmap(data, bytes); }
    Mapping(const Mapping&) = delete;
    Mapping& operator=(const Mapping&) = delete;
    void* data = MAP_FAILED;
private:
    size_t bytes;
};

// GPU input is one haloed window of the decoded, disk-backed FP32 burst.
class RawTiles {
    struct Frame {
        Mapping raw, kinds;
        Frame(const std::string& path, size_t sites)
            : raw(path + ".f32", sites * sizeof(float)), kinds(path + ".u8", sites) {}
    };

public:
    RawTiles(Brpx& gpu, U width, U height, const std::string& root, U frames,
             const std::vector<U>& sources, bool sample)
        : gpu(gpu), w(width), h(height), frames(frames), sample(sample) {
        const size_t sites = size_t(w) * h;
        if (sample) {
            const Mapping raw(root + "/raw.f32", frames * sites * sizeof(float));
            const Mapping kinds(root + "/kinds.u8", frames * sites);
            values.emplace(gpu.buffer(frames * sites * sizeof(float), raw.data));
            flags.emplace(gpu.buffer(frames * sites, kinds.data));
            window = {0, 0, w, h};
        } else {
            for (const U source : sources)
                mappings.push_back(std::make_unique<Frame>(root + "/" + std::to_string(source), sites));
        }
    }

    Buffer makeGuide(U4 shape) {
        const size_t bytes = size_t(w) * h * sizeof(float);
        auto guide = gpu.buffer(bytes);
        if (sample) gpu.call("n7v5_steer_guide", w, h, raw(), guide, shape);
        else {
            auto reference = gpu.buffer(bytes, mappings.front()->raw.data);
            gpu.call("n7v5_steer_guide", w, h, reference, guide, shape);
        }
        return guide;
    }

    U4 load(Rect q, U margin) {
        if (sample) return window;
        const U x = q.x > margin ? q.x - margin : 0;
        const U y = q.y > margin ? q.y - margin : 0;
        const U tw = std::min(w, q.x + q.w + margin) - x;
        const U th = std::min(h, q.y + q.h + margin) - y;
        if (x == window.x && y == window.y && tw == window.z && th == window.w) return window;

        const auto started = Clock::now();
        const size_t sites = size_t(tw) * th;
        if (sites > capacity) {
            values.reset();
            flags.reset();
            values.emplace(gpu.buffer(frames * sites * sizeof(float)));
            flags.emplace(gpu.buffer(frames * sites));
            tileRaw.resize(sites);
            tileKinds.resize(sites);
            capacity = sites;
        }
        for (U f = 0; f < frames; ++f) {
            const auto* raw = static_cast<const float*>(mappings[f]->raw.data);
            const auto* kinds = static_cast<const uint8_t*>(mappings[f]->kinds.data);
            for (U row = 0; row < th; ++row) {
                const size_t src = size_t(y + row) * w + x, dst = size_t(row) * tw;
                std::copy_n(raw + src, tw, tileRaw.data() + dst);
                std::copy_n(kinds + src, tw, tileKinds.data() + dst);
            }
            gpu.write(*values, tileRaw.data(), sites * sizeof(float), f * sites * sizeof(float));
            gpu.write(*flags, tileKinds.data(), sites, f * sites);
        }
        uploadMs += 1000 * aihdr::seconds(started);
        return window = {x, y, tw, th};
    }

    const Buffer& raw() const { return *values; }
    const Buffer& kinds() const { return *flags; }
    double uploadMs = 0;

private:
    Brpx& gpu;
    const U w, h, frames;
    const bool sample;
    U4 window{};
    size_t capacity = 0;
    std::optional<Buffer> values, flags;
    std::vector<std::unique_ptr<Frame>> mappings;
    std::vector<float> tileRaw;
    std::vector<uint8_t> tileKinds;
};

template <class T>
std::vector<T> readFile(const std::string& name, size_t size) {
    std::vector<T> result(size);
    std::ifstream stream(name, std::ios::binary);
    require(bool(stream.read(reinterpret_cast<char*>(result.data()), size * sizeof(T))), "Cannot read " + name);
    return result;
}

U4 phaseOrder(U4 cfa) {
    const U values[] = {cfa.x, cfa.y, cfa.z, cfa.w};
    U r = 4, b = 4, n = 0;
    for (U i = 0; i < 4; ++i) {
        if (values[i] == 0) r = i;
        if (values[i] == 1) ++n;
        if (values[i] == 2) b = i;
    }
    require(r < 4 && b < 4 && n == 2 && values[r ^ 1u] == 1 && values[b ^ 1u] == 1, "Invalid N7 CFA");
    return {r, r ^ 1u, b ^ 1u, b};
}

float median(std::vector<float> values) {
    const size_t mid = (values.size() - 1) / 2;
    std::nth_element(values.begin(), values.begin() + mid, values.end());
    return values[mid];
}

void fitFlow(Flow& flow, U w, U h) {
    const U gw = (w + 15) / 16, gh = (h + 15) / 16;
    const size_t samples = size_t(gw) * gh;
    const double scale = std::max(w, h);
    for (U f = 1; f < flow.accepted.size(); ++f) {
        if (!flow.accepted[f]) continue;
        const auto* values = flow.shifts.data() + f * samples;
        std::vector<float> xval(samples), yval(samples);
        for (size_t i = 0; i < samples; ++i) {
            xval[i] = values[i].x;
            yval[i] = values[i].y;
            flow.maxDisplacement = std::max({flow.maxDisplacement, std::abs(xval[i]), std::abs(yval[i])});
        }
        cv::Vec3d cx(median(xval), 0, 0), cy(median(yval), 0, 0);
        auto coordinates = [&](size_t i) {
            return cv::Vec3d(1, (16.0 * (i % gw) + 7.5 - w * .5) / scale,
                                (16.0 * (i / gw) + 7.5 - h * .5) / scale);
        };
        auto residual = [&](size_t i, const cv::Vec3d& a, const cv::Vec3d& b) {
            const auto p = coordinates(i);
            const double u = values[i].x - a.dot(p), v = values[i].y - b.dot(p);
            return 4.0 * (u * u + v * v);
        };
        auto fit = [&](bool robust) {
            cv::Matx33d gram = cv::Matx33d::zeros();
            cv::Vec3d rx{}, ry{};
            double mass = 0;
            for (size_t i = 0; i < samples; ++i) {
                const auto p = coordinates(i);
                const double weight = robust ? 1 / (1 + residual(i, cx, cy)) : 1;
                mass += weight;
                for (int j = 0; j < 3; ++j) {
                    for (int k = 0; k < 3; ++k) gram(j, k) += weight * p[j] * p[k];
                    rx[j] += weight * p[j] * values[i].x;
                    ry[j] += weight * p[j] * values[i].y;
                }
            }
            gram(1, 1) += mass * 1e-8;
            gram(2, 2) += mass * 1e-8;
            const auto inverse = gram.inv();
            return std::pair{inverse * rx, inverse * ry};
        };
        auto [olsX, olsY] = fit(false);
        double difference = 0;
        for (size_t i = 0; i < samples; ++i)
            difference += std::log1p(residual(i, olsX, olsY)) - std::log1p(residual(i, cx, cy));
        if (difference <= 0) { cx = olsX; cy = olsY; }
        for (int i = 0; i < 5; ++i) std::tie(cx, cy) = fit(true);
        flow.affine[f] = {float(cx[0]), float(cy[0]), float(cx[1]), float(cy[1]), float(cx[2]), float(cy[2])};
    }
}

Flow readClassic(const std::string& root, U w, U h, U frames, std::vector<U>& sourceIndices) {
    const U gw = (w + 15) / 16, gh = (h + 15) / 16;
    Flow result;
    const size_t grid = size_t(gw) * gh;
    Mapping file(root + "/n7-classic.bin", frames + frames * grid * sizeof(Position));
    const auto* bytes = static_cast<const uint8_t*>(file.data);
    require(bytes[0] == 1 && *std::max_element(bytes, bytes + frames) == 1,
            "Invalid Classic frame flags");
    for (U f = 0; f < frames; ++f) if (bytes[f]) sourceIndices.push_back(f);
    result.accepted.assign(sourceIndices.size(), 1);
    result.shifts.resize(sourceIndices.size() * grid);
    for (size_t f = 0; f < sourceIndices.size(); ++f)
        std::memcpy(result.shifts.data() + f * grid, bytes + frames + sourceIndices[f] * grid * sizeof(Position),
                    grid * sizeof(Position));
    // Classic registration reports only accepted frames; their reliability is uniformly 1.
    result.reliability = {1.f};
    fitFlow(result, w, h);
    return result;
}

class Inference {
public:
    Inference(JNIEnv* env, jobject model, U cells)
        : env(env), model(model), cells(cells), frameCells(cells == 32 ? 32 : cells + 8),
          frame(size_t(frameCells)*frameCells*17), trust(size_t(frameCells)*frameCells),
          offset(2*trust.size()),
          delta(size_t(cells)*cells*16*3) {
        jclass cls = env->GetObjectClass(model);
        frameMethod = env->GetMethodID(cls, "frame", "(Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;)V");
        priorMethod = env->GetMethodID(cls, "prior", "(Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;)V");
        require(frameMethod && priorMethod, "Cannot bind N7 V5 model");
        env->DeleteLocalRef(cls);
        trustBuffer = wrap(trust.data(), trust.size());
        offsetBuffer = wrap(offset.data(), offset.size());
        deltaBuffer = wrap(delta.data(), delta.size());
    }
    ~Inference() {
        env->DeleteLocalRef(trustBuffer);
        env->DeleteLocalRef(offsetBuffer);
        env->DeleteLocalRef(deltaBuffer);
    }
    void checkFrame(const float* input) {
        auto buffer = wrap(input, frame.size());
        run(frameMethod, buffer, trustBuffer, offsetBuffer);
        env->DeleteLocalRef(buffer);
        require(!env->ExceptionCheck(), "N7 V5 FrameCheck failed");
    }
    void restore(const float* stats, const float* aux) {
        auto statsBuffer = wrap(stats, statsCount());
        auto auxBuffer = wrap(aux, auxCount());
        run(priorMethod, statsBuffer, auxBuffer, deltaBuffer);
        env->DeleteLocalRef(statsBuffer);
        env->DeleteLocalRef(auxBuffer);
        require(!env->ExceptionCheck(), "N7 V5 prior failed");
    }
    size_t statsCount() const { return size_t(cells)*cells*16*18; }
    size_t auxCount() const { return size_t(cells)*cells*24; }

    const U cells, frameCells;
    std::vector<float> frame, trust, offset, delta;
private:
    JNIEnv* env;
    jobject model;
    jmethodID frameMethod, priorMethod;
    jobject trustBuffer, offsetBuffer, deltaBuffer;
    jobject wrap(const float* data, size_t count) {
        auto buffer = env->NewDirectByteBuffer(const_cast<float*>(data), count * sizeof(float));
        require(buffer, "Cannot bind N7 V5 tensor buffer");
        return buffer;
    }
    void run(jmethodID method, jobject a, jobject b, jobject c) {
        env->CallVoidMethod(model, method, a, b, c);
    }
};

class Pipeline {
    struct Prepared {
        U fx, fy, fw, fh;
        Buffer available, censored, frameInputs;
    };

    struct Evidence {
        U fx, fy, fw, fh;
        Buffer available, censored, confidence, offset;
    };

    struct Features {
        Buffer physical, amp, sigma, valid;
        U tensorSlot;
    };

    struct Tensors {
        Buffer stats, aux;
    };

    struct Scratch {
        std::optional<Buffer> buffer;
        size_t capacity = 0;
    };

public:
    Pipeline(Brpx& gpu, Inference& net, U width, U height, U4 cfa, const float* noise,
             RawTiles& tiles, const Flow& registration, const Buffer& flow, const Buffer& reliability)
        : gpu(gpu), net(net), w(width), h(height), frames(U(registration.accepted.size())),
          cfa(cfa), order(phaseOrder(cfa)), tiles(tiles), registration(registration),
          flow(flow), reliability(reliability), uniformReliability(registration.reliability.size() == 1) {
        std::array<float, 4> a{}, b{};
        for (U f = 0; f < frames; ++f) {
            const float* values = noise + 8 * f;
            alpha[f] = {values[0], values[1], values[2], values[3]};
            beta[f] = {values[4], values[5], values[6], values[7]};
            for (U p = 0; p < 4; ++p) { a[p] += values[p] / frames; b[p] += values[p+4] / frames; }
        }
        auto rgb = [&](const auto& p) {
            const float g = (p[order.y] + p[order.z]) * .5f;
            return F4{p[order.x], g, p[order.w], .25f * (p[order.x] + 2*g + p[order.w])};
        };
        alphaRgb = rgb(a);
        betaRgb = rgb(b);
        guide = tiles.makeGuide({w, h, order.y, order.z});
    }

private:
    Prepared prepareFrameInputs(Rect q) {
        const U sw = w / 2, sh = h / 2, pw = q.w / 2, ph = q.h / 2;
        require(pw <= net.cells && ph <= net.cells, "N7 tile exceeds graph");
        const U fx = q.x > 8 ? q.x - 8 : 0, fy = q.y > 8 ? q.y - 8 : 0;
        const U fw = (std::min(w, q.x + q.w + 8) - fx) / 2;
        const U fh = (std::min(h, q.y + q.h + 8) - fy) / 2;
        const U gw = (w + 15) / 16, gh = (h + 15) / 16, mapPlane = fw * fh, cellPlane = pw * ph;
        const U x0 = fx / 2, y0 = fy / 2;
        const U sx = x0 > displacement() ? x0 - displacement() : 0;
        const U sy = y0 > displacement() ? y0 - displacement() : 0;
        const U sr = std::min(sw, x0 + fw + displacement()), sb = std::min(sh, y0 + fh + displacement());
        const U hy = sy > 4 ? sy - 4 : 0, hb = std::min(sh, sb + 4);
        const U ew = sr - sx, eh = sb - sy;
        const U4 image{w, h, frames, uniformReliability};
        const I4 expected{int(sx), int(sy), int(ew), int(eh)};
        const U4 rawWindow = loadRaw(q);
        auto available = floats(frames * 4 * cellPlane), censored = floats(frames * 4 * cellPlane);
        auto frameInputs = gpu.hostBuffer(size_t(std::max(1u, frames - 1)) * 17 * mapPlane * sizeof(float));
        {
            const auto& horizontal = workspace(lowpassHorizontal, size_t(frames) * 8 * ew * (hb - hy));
            const auto& lowpass = workspace(lowpassVertical, size_t(frames) * 4 * ew * eh);
            const Lowpass p{image, expected, {int(hy), int(hb-hy), 0, 0}, rawWindow};
            gpu.dispatch("n7v5_lowpass_h", ew, hb-hy, frames*4, tiles.raw(), tiles.kinds(), horizontal, p);
            gpu.dispatch("n7v5_lowpass_v", ew, eh, frames*4, horizontal, lowpass, p);
            Inputs args{image, {gw, gh, w, h}, {x0, y0, fw, fh}, {(q.x-fx)/2, (q.y-fy)/2, pw, ph},
                        expected, order, rawWindow};
            FrameParameters frameArgs[MaxFrames];
            for (U f = 0; f < frames; ++f) {
                const auto& m = registration.affine[f];
                frameArgs[f] = {alpha[f], beta[f], {m[0], m[1], m[2], m[3]}, {m[4], m[5], 0, 0}};
            }
            auto frameParameters = gpu.buffer(frames * sizeof(FrameParameters), frameArgs);
            gpu.call("n7v5_frame_inputs_f32", fw, fh, tiles.raw(), tiles.kinds(), flow, reliability, lowpass,
                     frameInputs, available, censored, frameParameters, args);
        }
        return {fx, fy, fw, fh, std::move(available), std::move(censored), std::move(frameInputs)};
    }

    Evidence evaluateFrames(Rect q) {
        const auto start = Clock::now();
        auto inputs = prepared ? std::move(*prepared) : prepareFrameInputs(q);
        prepared.reset();
        auto [confidence, offset] = checkFrames(inputs.frameInputs, inputs.fw, inputs.fh);
        frameMs += elapsed(start);
        return {inputs.fx, inputs.fy, inputs.fw, inputs.fh, std::move(inputs.available),
                std::move(inputs.censored), std::move(confidence), std::move(offset)};
    }

    Features prepareFeatures(Rect q, const Evidence& evidence, U slot) {
        const auto& [fx, fy, fw, fh, available, censored, confidence, offset] = evidence;
        const U pw = q.w / 2, ph = q.h / 2, cellPlane = pw * ph;
        const U x2 = q.w * 2, y2 = q.h * 2, padded = net.cells * 4;
        const U gw = (w + 15) / 16, gh = (h + 15) / 16;
        const size_t rgb = size_t(x2) * y2 * 3;
        const auto& weight = workspace(moments[0], rgb);
        const auto& sum = workspace(moments[1], rgb);
        const auto& mx = workspace(moments[2], rgb);
        const auto& my = workspace(moments[3], rgb);
        const auto& clipping = workspace(moments[4], rgb);
        const U4 query{q.x, q.y, q.w, q.h};
        if (!steerGradient) {
            const size_t side = 2 * net.cells;
            steerGradient.emplace(floats(2 * (side + 3) * (side + 3)));
            steerPrecision.emplace(floats(4 * (side + 1) * (side + 1)));
        }
        gpu.call("n7v5_steer_gradient", q.w + 3, q.h + 3, guide, *steerGradient, U4{w, h, 0, 0}, query);
        gpu.call("n7v5_steer_precision", q.w + 1, q.h + 1, *steerGradient, *steerPrecision, query);
        const U4 rawWindow = loadRaw(q);
        const Unfold up{{w, h, frames, 3}, {gw, gh, fw, fh}, query, {fx, fy, 0, 0}, cfa, rawWindow};
        gpu.call("n7v5_unfold", x2, y2, tiles.raw(), tiles.kinds(), flow, confidence, offset, *steerPrecision,
                 weight, sum, mx, my, clipping, up);
        auto physical = fill(sum, weight, q);
        auto packed = floats(3*cellPlane), cellAmp = floats(cellPlane), base = floats(3*cellPlane);
        auto amp = floats(cellPlane), sigma = floats(3*cellPlane), valid = gpu.buffer(3*cellPlane);
        if (!tensors[slot]) {
            tensors[slot].emplace(Tensors{gpu.hostBuffer(net.statsCount()*sizeof(float)),
                                         gpu.hostBuffer(net.auxCount()*sizeof(float))});
        }
        const auto& [stats, aux] = *tensors[slot];
        const Norm norm{{pw, ph, net.cells, net.cells}, {w, h, frames, 1}, {q.x, q.y, (q.x-fx)/2, (q.y-fy)/2},
                        {fw, fh, 1, uniformReliability}, cfa, order, alphaRgb, betaRgb, {1, 1, 1, 0}, rawWindow};
        gpu.call("n7v5_norm_pack", pw, ph, physical, packed, cellAmp, norm);
        gpu.call("n7v5_norm_base_amp", pw, ph, packed, cellAmp, base, amp, sigma, norm);
        gpu.call("n7v5_norm_statistics_f32", padded, padded, physical, weight, sum, mx, my, clipping, base, amp, stats, norm);
        gpu.call("n7v5_norm_auxiliary_f32", net.cells, net.cells, tiles.raw(), tiles.kinds(), reliability, available, censored,
                 confidence, physical, base, amp, sigma, aux, valid, norm);
        return {std::move(physical), std::move(amp), std::move(sigma), std::move(valid), slot};
    }

public:
    std::vector<float> tile(Rect q, Rect core, std::optional<Rect> next = {}, std::optional<Rect> afterNext = {}) {
        auto start = Clock::now();
        auto features = ahead ? std::move(*ahead) : prepareFeatures(q, evaluateFrames(q), 0);
        ahead.reset();
        featureMs += elapsed(start);
        std::optional<Evidence> nextEvidence;
        if (next) nextEvidence.emplace(evaluateFrames(*next));
        const auto& [physical, amp, sigma, valid, slot] = features;
        const auto& [stats, aux] = *tensors[slot];
        start = Clock::now();
        {
            auto statsMap = gpu.mapRead(stats, net.statsCount()*sizeof(float));
            auto auxMap = gpu.mapRead(aux, net.auxCount()*sizeof(float));
            const auto* statsData = stage(stats, statsMap.get(), net.statsCount(), statsFallback);
            const auto* auxData = stage(aux, auxMap.get(), net.auxCount(), auxFallback);
            featureMs += elapsed(start);
            start = Clock::now();
            std::future<void> lookahead;
            if (next) {
                const U nextSlot = 1-slot;
                // The host can queue future OpenCL work while the current tile is on HTP.
                // Both paths keep their own tensor slot until this submission joins.
                lookahead = std::async(std::launch::async, [&, nextSlot] {
                    const auto submitted = Clock::now();
                    ahead.emplace(prepareFeatures(*next, *nextEvidence, nextSlot));
                    nextEvidence.reset();
                    if (afterNext) prepared.emplace(prepareFrameInputs(*afterNext));
                    gpu.flush();
                    lookaheadMs += elapsed(submitted);
                });
            }
            start = Clock::now();
            net.restore(statsData, auxData);
            priorMs += elapsed(start);
            if (lookahead.valid()) {
                start = Clock::now();
                lookahead.get();
                lookaheadWaitMs += elapsed(start);
            }
        }
        start = Clock::now();
        const U pw = q.w / 2, ph = q.h / 2, padded = net.cells * 4;
        const U x2 = core.w * 2, y2 = core.h * 2;
        const size_t rgb = size_t(x2) * y2 * 3;
        auto residual = floats(net.delta.size(), net.delta.data());
        auto output = floats(rgb), failure = gpu.zeros(sizeof(U));
        const Finish p{{pw, ph, padded, padded}, {2*(core.x-q.x), 2*(core.y-q.y), x2, y2},
                       {std::sqrt(betaRgb.x), std::sqrt(betaRgb.y), std::sqrt(betaRgb.z), 0},
                       {1, 1, 1, 0}};
        gpu.dispatch("n7v5_apply_residual", x2, y2, 3, physical, residual, amp, sigma, valid, output, failure, p);
        U bad;
        gpu.read(failure, &bad, sizeof(bad));
        require(!bad, "Nonfinite N7 V5 output");
        std::vector<float> result(rgb);
        gpu.read(output, result.data(), rgb*sizeof(float));
        outputMs += elapsed(start);
        return result;
    }

    double frameMs = 0, featureMs = 0, priorMs = 0, outputMs = 0, frameInferenceMs = 0, lookaheadMs = 0;
    double lookaheadWaitMs = 0;
    U mappedInputs = 0, copiedInputs = 0;
private:
    Brpx& gpu;
    Inference& net;
    const U w, h, frames;
    const U4 cfa, order;
    RawTiles& tiles;
    const Flow& registration;
    const Buffer &flow, &reliability;
    const bool uniformReliability;
    F4 alpha[MaxFrames], beta[MaxFrames], alphaRgb, betaRgb;
    std::optional<Prepared> prepared;
    std::optional<Features> ahead;
    Buffer guide{nullptr, nullptr};
    std::optional<Buffer> steerGradient, steerPrecision;
    Scratch lowpassHorizontal, lowpassVertical;
    std::array<Scratch, 5> moments;
    std::array<std::optional<Tensors>, 2> tensors;
    std::vector<float> frameFallback, statsFallback, auxFallback;

    static double elapsed(Clock::time_point start) { return 1000 * aihdr::seconds(start); }
    U displacement() const { return U(std::ceil(registration.maxDisplacement)) / 2 + 3; }
    U4 loadRaw(Rect q) {
        // FrameCheck extends the query by 8 sensor pixels, then lowpass reads another 4 Bayer cells.
        // displacement() also covers bilinear taps, the learned ±0.5-pixel offset, and unfold taps.
        return tiles.load(q, 16 + 2 * displacement());
    }
    Buffer floats(size_t count, const float* data = nullptr) { return gpu.buffer(count*sizeof(float), data); }

    const Buffer& workspace(Scratch& scratch, size_t count) {
        // The in-order queue finishes each previous use before the next dispatch writes here.
        if (count > scratch.capacity) {
            scratch.buffer.emplace(floats(count));
            scratch.capacity = count;
        }
        return *scratch.buffer;
    }

    const float* stage(const Buffer& buffer, const void* mapped, size_t count, std::vector<float>& fallback) {
        if (mapped) {
            ++mappedInputs;
            return static_cast<const float*>(mapped);
        }
        ++copiedInputs;
        fallback.resize(count);
        gpu.read(buffer, fallback.data(), count*sizeof(float));
        return fallback.data();
    }

    std::pair<Buffer, Buffer> checkFrames(const Buffer& inputs, U w, U h) {
        const size_t plane = size_t(w) * h, stride = net.frameCells;
        if (frames == 1) return {floats(1), floats(1)};
        const size_t count = (frames-1)*17*plane;
        std::vector<float> confidence((frames-1)*plane), shifts((frames-1)*2*plane);
        auto inputMap = gpu.mapRead(inputs, count*sizeof(float));
        const float* all = stage(inputs, inputMap.get(), count, frameFallback);
        const bool pad = w != stride || h != stride;
        // Only the valid rectangle is overwritten below; the zero border is shared by all frames.
        if (pad) {
            for (U y = 0; y < h; ++y) {
                auto row = net.frame.data() + y*stride*17;
                std::fill(row + w*17, row + stride*17, 0.f);
            }
            std::fill(net.frame.data() + h*stride*17, net.frame.data() + net.frame.size(), 0.f);
        }
        for (U f = 0; f < frames-1; ++f) {
            if (!registration.accepted[f + 1]) continue;
            const float* input = all + f*plane*17;
            if (pad) {
                for (U y = 0; y < h; ++y)
                    std::copy_n(input + size_t(y)*w*17, w*17, net.frame.data() + y*stride*17);
                input = net.frame.data();
            }
            const auto start = Clock::now();
            net.checkFrame(input);
            frameInferenceMs += elapsed(start);
            for (U y = 0; y < h; ++y) for (U x = 0; x < w; ++x) {
                const size_t i = y*w + x, j = y*stride + x;
                const float c = std::clamp(net.trust[j], 0.f, 1.f);
                confidence[f*plane+i] = c;
                for (U p = 0; p < 2; ++p) shifts[(f*2+p)*plane+i] = net.offset[2*j+p];
            }
        }
        return {floats(confidence.size(), confidence.data()), floats(shifts.size(), shifts.data())};
    }

    Buffer fill(const Buffer& sum, const Buffer& weight, Rect q) {
        struct Level { U w, h, globalW, globalH; Buffer sum, weight; };
        std::vector<Level> levels;
        levels.reserve(7);
        levels.push_back({q.w*2, q.h*2, w*2, h*2, Buffer(nullptr, sum.get_deleter()), Buffer(nullptr, sum.get_deleter())});
        for (U i = 0; i < 6 && std::min(levels.back().globalW, levels.back().globalH) >= 4; ++i) {
            const auto& prev = levels.back();
            const U nw=(prev.w+1)/2, nh=(prev.h+1)/2;
            auto s = floats(3*nw*nh), m = floats(3*nw*nh);
            gpu.dispatch("n7v5_fill_downsample", nw, nh, 3, i ? prev.sum : sum, i ? prev.weight : weight,
                         s, m, U4{prev.w, prev.h, nw, nh});
            levels.push_back({nw, nh, (prev.globalW+1)/2, (prev.globalH+1)/2, std::move(s), std::move(m)});
        }
        const auto& last = levels.back();
        auto estimate = floats(3*last.w*last.h);
        struct { U4 dimensions; F4 floor; } coarsest{{last.w, last.h, levels.size() > 1, 0}, {Floor, 1e-3f, 0, 0}};
        gpu.dispatch("n7v5_fill_coarsest", last.w, last.h, 3, levels.size() > 1 ? last.sum : sum,
                     levels.size() > 1 ? last.weight : weight, estimate, coarsest);
        for (int i=int(levels.size())-2; i>=0; --i) {
            const auto& fine=levels[i];
            const auto& coarse=levels[i+1];
            auto output=floats(3*fine.w*fine.h);
            const FillUp args{{fine.h,fine.w,2*q.y>>i,2*q.x>>i},
                              {coarse.h,coarse.w,coarse.globalH,coarse.globalW},
                              {float(double(coarse.globalH)/fine.globalH),float(double(coarse.globalW)/fine.globalW),Floor,0}};
            gpu.dispatch("n7v5_fill_upsample", fine.w, fine.h, 3, i ? fine.sum : sum, i ? fine.weight : weight,
                         estimate, output, args);
            estimate=std::move(output);
        }
        return estimate;
    }
};

std::string jtext(JNIEnv* env, jstring value) {
    const char* chars = env->GetStringUTFChars(value, nullptr);
    require(chars, "Cannot read N7 path");
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

Brpx& gpuEngine(const std::string& kernel) {
    static std::unique_ptr<Brpx> engine;
    if (!engine) {
        auto candidate = std::make_unique<Brpx>();
        const bool adreno = candidate->deviceName().find("Adreno") != std::string::npos;
        const char* options = adreno ? "-cl-std=CL1.2 -DN7V5_NATIVE_EXP" : "-cl-std=CL1.2";
        candidate->build(kernel, {"n7v5_lowpass_h", "n7v5_lowpass_v", "n7v5_frame_inputs_f32",
            "n7v5_steer_guide", "n7v5_steer_gradient", "n7v5_steer_precision", "n7v5_unfold",
            "n7v5_fill_downsample", "n7v5_fill_coarsest", "n7v5_fill_upsample", "n7v5_norm_pack", "n7v5_norm_base_amp",
            "n7v5_norm_statistics_f32", "n7v5_norm_auxiliary_f32", "n7v5_apply_residual"}, options);
        engine = std::move(candidate);
    }
    return *engine;
}

class Output {
public:
    Output(JNIEnv* env, jobject bitmap, U width, U height, int flip, const double* matrix,
           const n7::RenderCalibration& calibration)
        : env(env), bitmap(bitmap), width(width), height(height), flip(flip),
          preview(matrix, calibration.exposure), calibration(calibration) {
        require(!AndroidBitmap_getInfo(env, bitmap, &info) && info.format == ANDROID_BITMAP_FORMAT_RGBA_8888
            && info.width == (flip >= 5 ? height : width) && info.height == (flip >= 5 ? width : height),
            "Invalid N7 output bitmap");
        require(!AndroidBitmap_lockPixels(env, bitmap, reinterpret_cast<void**>(&pixels)), "Cannot lock output bitmap");
    }
    ~Output() { AndroidBitmap_unlockPixels(env, bitmap); }
    void paste(Rect core, const std::vector<float>& rgb) {
        const U stride = core.w * 2, plane = stride * core.h * 2;
        for (U y = core.y*2; y < (core.y+core.h)*2; ++y) {
            if (calibration.mapCount) calibration.gains(y, 2*core.x, stride, rowGains);
            for (U x = core.x*2; x < (core.x+core.w)*2; ++x) {
                const size_t i = size_t(y-2*core.y)*stride + x-2*core.x;
                U dx=x, dy=y;
                if (flip == 3) { dx=width-1-x; dy=height-1-y; }
                if (flip == 5) { dx=y; dy=width-1-x; }
                if (flip == 6) { dx=height-1-y; dy=x; }
                auto* dst = pixels + size_t(dy)*info.stride + 4*dx;
                const auto* gain = calibration.mapCount ? &rowGains[x-2*core.x] : nullptr;
                preview.pixel(rgb[i], rgb[i+plane], rgb[i+2*plane], dst, gain);
            }
        }
    }
private:
    JNIEnv* env;
    jobject bitmap;
    U width, height;
    int flip;
    AndroidBitmapInfo info{};
    uint8_t* pixels = nullptr;
    n7::Preview preview;
    const n7::RenderCalibration& calibration;
    std::vector<std::array<float, 3>> rowGains;
};
}

extern "C" JNIEXPORT jdoubleArray JNICALL Java_com_prismraw_camera_N7Job_runNative(
    JNIEnv* env, jobject self, jobject model, jstring kernels, jstring directory, jint width, jint height,
    jint flip, jintArray cfa, jfloatArray coefficients, jdoubleArray transform, jfloat previewExposureScale,
    jobject bitmap, jint cells) {
    try {
        require(width >= 64 && height >= 64 && !((width | height) & 1) && (cells == Cells || cells == 32),
                "Unsupported N7 Bayer dimensions");
        const U w=width, h=height, gw=(w+15)/16, gh=(h+15)/16;
        const size_t sites=size_t(w)*h;
        const std::string root=jtext(env,directory);
        std::array<jint,4> phases{};
        env->GetIntArrayRegion(cfa,0,4,phases.data());
        const U4 layout{U(phases[0]), U(phases[1]), U(phases[2]), U(phases[3])};
        const auto noiseValues=env->GetArrayLength(coefficients);
        require(noiseValues >= 8 && noiseValues <= MaxFrames*8 && noiseValues%8 == 0,
                "Unsupported N7 frame count");
        const U capturedFrames=noiseValues/8;
        float noise[MaxFrames*8]{};
        double matrix[9]{};
        env->GetFloatArrayRegion(coefficients,0,noiseValues,noise);
        env->GetDoubleArrayRegion(transform,0,9,matrix);
        auto started=Clock::now();
        const bool sample=bitmap==nullptr;
        Flow motion;
        std::vector<U> sourceIndices;
        static std::mutex gpuMutex;
        std::scoped_lock lock(gpuMutex);
        auto& gpu=gpuEngine(jtext(env,kernels));
        Inference net(env,model,cells);
        __android_log_print(ANDROID_LOG_INFO, "JCamN7", "OpenCL max buffer: %llu bytes",
                            static_cast<unsigned long long>(gpu.maxBufferBytes()));
        if (sample) {
            motion.accepted.assign(capturedFrames,1);
            motion.shifts=readFile<Position>(root+"/flow.f32", capturedFrames*gw*gh);
            motion.reliability=readFile<float>(root+"/reliability.f32", capturedFrames*sites/4);
            fitFlow(motion,w,h);
        } else {
            auto await = env->GetMethodID(env->GetObjectClass(self),"awaitAlignment","()V");
            require(await != nullptr,"N7 alignment callback missing");
            env->CallVoidMethod(self,await);
            require(!env->ExceptionCheck(),"Classic NEON registration failed");
            motion=readClassic(root,w,h,capturedFrames,sourceIndices);
            for (U f=0; f<sourceIndices.size(); ++f) {
                const U source = sourceIndices[f];
                if (source != f) std::copy_n(noise+8*source,8,noise+8*f);
            }
        }
        RawTiles tiles(gpu,w,h,root,U(motion.accepted.size()),sourceIndices,sample);
        const double prepare=1000*aihdr::seconds(started);
        auto flow=gpu.buffer(motion.shifts.size()*sizeof(Position),motion.shifts.data());
        auto reliability=gpu.buffer(motion.reliability.size()*sizeof(float),motion.reliability.data());
        Pipeline pipeline(gpu,net,w,h,layout,noise,tiles,motion,flow,reliability);
        const auto progress=env->GetMethodID(env->GetObjectClass(self),"progress","(II)V");
        const U total=((w+Core-1)/Core)*((h+Core-1)/Core);
        U completed=0;
        uint64_t dngClipped=0;
        double dngWriteMs=0, renderCpuMs=0, renderWaitMs=0;
        const n7::RenderCalibration calibration(root+"/n7-render.bin", 2*w, 2*h, phases, previewExposureScale);
        if (sample) {
            const Rect whole{0,0,w,h};
            auto result=pipeline.tile(whole,whole);
            std::ofstream file(root+"/android-out.f32",std::ios::binary);
            require(bool(file.write(reinterpret_cast<const char*>(result.data()),result.size()*sizeof(float))),
                    "Cannot write N7 sample");
            completed=1;
        } else {
            n7::DngRaster dng(root+"/result.dng", 2*w, 2*h);
            Output output(env,bitmap,2*w,2*h,flip,matrix,calibration);
            std::future<void> rendering;
            auto finishRendering = [&] {
                if (!rendering.valid()) return;
                const auto start = Clock::now();
                rendering.get();
                renderWaitMs += 1000*aihdr::seconds(start);
            };
            const U halo=2*Halo;
            const U columns=(w+Core-1)/Core;
            auto coreAt = [&](U index) {
                const U x=(index%columns)*Core, y=(index/columns)*Core;
                return Rect{x,y,std::min(Core,w-x),std::min(Core,h-y)};
            };
            auto withHalo = [&](Rect core) {
                const U left=core.x>halo?core.x-halo:0, top=core.y>halo?core.y-halo:0;
                return Rect{left,top,std::min(w,core.x+core.w+halo)-left,std::min(h,core.y+core.h+halo)-top};
            };
            while (completed < total) {
                const auto core=coreAt(completed), tile=withHalo(core);
                auto upcoming = [&](U index) -> std::optional<Rect> {
                    if (index >= total) return {};
                    return withHalo(coreAt(index));
                };
                auto rgb = pipeline.tile(tile,core,upcoming(completed+1),upcoming(completed+2));
                finishRendering();
                // The bitmap and DNG have one writer, with one completed tile in flight.
                rendering = std::async(std::launch::async, [&, core, rgb = std::move(rgb)] {
                    const auto renderStarted = Clock::now();
                    output.paste(core,rgb);
                    const auto writeStarted = Clock::now();
                    renderCpuMs += 1000*aihdr::seconds(renderStarted);
                    dng.write(2*core.x,2*core.y,2*core.w,2*core.h,rgb);
                    dngWriteMs += 1000*aihdr::seconds(writeStarted);
                });
                env->CallVoidMethod(self,progress,++completed,total);
                require(!env->ExceptionCheck(),"N7 progress callback failed");
            }
            finishRendering();
            dngClipped=dng.clipped;
        }
        struct rusage resources{};
        getrusage(RUSAGE_SELF,&resources);
        const double values[]{prepare,pipeline.frameMs,pipeline.featureMs,pipeline.priorMs,pipeline.outputMs,
                       1000*aihdr::seconds(started),double(resources.ru_maxrss),double(completed),double(cells),
                       double(Halo),pipeline.frameInferenceMs,double(pipeline.mappedInputs),double(pipeline.copiedInputs),
                       pipeline.lookaheadMs,double(std::count(motion.accepted.begin(),motion.accepted.end(),1)),
                       dngWriteMs,double(dngClipped),n7::DngRaster::Offset,n7::DngRaster::Black,
                        n7::DngRaster::Scale,n7::DngRaster::White,calibration.exposure,double(calibration.mapCount),
                       calibration.darktableEv,calibration.meterSamples,renderCpuMs,renderWaitMs,
                       pipeline.lookaheadWaitMs,tiles.uploadMs};
        auto result=env->NewDoubleArray(std::size(values));
        env->SetDoubleArrayRegion(result,0,std::size(values),values);
        return result;
    } catch (const std::exception& error) {
        if (!env->ExceptionCheck()) {
            jclass klass=env->FindClass("java/io/IOException");
            if (klass) env->ThrowNew(klass,error.what());
        }
        return nullptr;
    }
}
