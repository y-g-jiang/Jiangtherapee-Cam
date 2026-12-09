#pragma once

#include "runtime.hpp"
#include <map>
#include <memory>
#include <opencv2/imgproc.hpp>
#include <random>

namespace aihdr {

class Brpx {
    using Handle = void*;
    using UInt = unsigned;
    using Flags = uint64_t;
    Library library{"libOpenCL.so"};

    int (*platforms)(UInt,Handle*,UInt*) = library.symbol<decltype(platforms)>("clGetPlatformIDs");
    int (*devices)(Handle,Flags,UInt,Handle*,UInt*) = library.symbol<decltype(devices)>("clGetDeviceIDs");
    int (*device_info)(Handle,UInt,size_t,void*,size_t*) = library.symbol<decltype(device_info)>("clGetDeviceInfo");
    Handle (*create_context)(const intptr_t*,UInt,const Handle*,void*,void*,int*) = library.symbol<decltype(create_context)>("clCreateContext");
    Handle (*create_queue)(Handle,Handle,Flags,int*) = library.symbol<decltype(create_queue)>("clCreateCommandQueue");
    Handle (*create_program)(Handle,UInt,const char**,const size_t*,int*) = library.symbol<decltype(create_program)>("clCreateProgramWithSource");
    int (*build_program)(Handle,UInt,const Handle*,const char*,void*,void*) = library.symbol<decltype(build_program)>("clBuildProgram");
    int (*build_info)(Handle,Handle,UInt,size_t,void*,size_t*) = library.symbol<decltype(build_info)>("clGetProgramBuildInfo");
    Handle (*create_kernel)(Handle,const char*,int*) = library.symbol<decltype(create_kernel)>("clCreateKernel");
    Handle (*create_buffer)(Handle,Flags,size_t,void*,int*) = library.symbol<decltype(create_buffer)>("clCreateBuffer");
    int (*set_argument)(Handle,UInt,size_t,const void*) = library.symbol<decltype(set_argument)>("clSetKernelArg");
    int (*enqueue)(Handle,Handle,UInt,const size_t*,const size_t*,const size_t*,UInt,const Handle*,Handle*) = library.symbol<decltype(enqueue)>("clEnqueueNDRangeKernel");
    int (*flush_queue)(Handle) = library.symbol<decltype(flush_queue)>("clFlush");
    int (*copy_in)(Handle,Handle,UInt,size_t,size_t,const void*,UInt,const Handle*,Handle*) =
        library.symbol<decltype(copy_in)>("clEnqueueWriteBuffer");
    int (*copy_out)(Handle,Handle,UInt,size_t,size_t,void*,UInt,const Handle*,Handle*) = library.symbol<decltype(copy_out)>("clEnqueueReadBuffer");
    int (*copy_buffer)(Handle,Handle,Handle,size_t,size_t,size_t,UInt,const Handle*,Handle*) =
        library.symbol<decltype(copy_buffer)>("clEnqueueCopyBuffer");
    void* (*map_buffer)(Handle,Handle,UInt,Flags,size_t,size_t,UInt,const Handle*,Handle*,int*) =
        library.symbol<decltype(map_buffer)>("clEnqueueMapBuffer");
    int (*unmap_buffer)(Handle,Handle,void*,UInt,const Handle*,Handle*) =
        library.symbol<decltype(unmap_buffer)>("clEnqueueUnmapMemObject");
    int (*fill_buffer)(Handle,Handle,const void*,size_t,size_t,size_t,UInt,const Handle*,Handle*) = library.symbol<decltype(fill_buffer)>("clEnqueueFillBuffer");
    int (*release_buffer)(Handle) = library.symbol<decltype(release_buffer)>("clReleaseMemObject");
    int (*release_kernel)(Handle) = library.symbol<decltype(release_kernel)>("clReleaseKernel");
    int (*release_program)(Handle) = library.symbol<decltype(release_program)>("clReleaseProgram");
    int (*release_queue)(Handle) = library.symbol<decltype(release_queue)>("clReleaseCommandQueue");
    int (*release_context)(Handle) = library.symbol<decltype(release_context)>("clReleaseContext");
    Handle device = nullptr, context = nullptr, queue = nullptr;
    std::vector<Handle> programs;
    std::map<std::string,Handle> kernels;

    static void checked(int code, const std::string& operation) {
        if (code) throw std::runtime_error(operation + " OpenCL " + std::to_string(code));
    }

    struct alignas(16) Float3 { float x, y, z, padding = 0; };

public:
    using Buffer = std::unique_ptr<void, int(*)(void*)>;
    static constexpr int White = 16383;
    static constexpr float InverseWhite = 1.f / White;

    Brpx() {
        Handle platform = nullptr;
        checked(platforms(1, &platform, nullptr), "platform");
        checked(devices(platform, 4, 1, &device, nullptr), "GPU");
        int code = 0;
        context = create_context(nullptr, 1, &device, nullptr, nullptr, &code);
        checked(code, "context");
        queue = create_queue(context, device, 0, &code);
        checked(code, "queue");
    }

    ~Brpx() {
        for (auto& entry : kernels) release_kernel(entry.second);
        for (auto program : programs) release_program(program);
        if (queue) release_queue(queue);
        if (context) release_context(context);
    }

    std::string deviceName() const {
        constexpr UInt name = 0x102b;
        size_t bytes = 0;
        checked(device_info(device, name, 0, nullptr, &bytes), "device name length");
        std::vector<char> value(bytes);
        checked(device_info(device, name, bytes, value.data(), nullptr), "device name");
        return value.empty() ? std::string{} : std::string(value.data());
    }

    uint64_t maxBufferBytes() const {
        uint64_t bytes = 0;
        checked(device_info(device, 0x1010, sizeof(bytes), &bytes, nullptr), "max allocation size");
        return bytes;
    }

    void build(const std::string& path, std::initializer_list<const char*> names,
               const std::string& options = "-cl-std=CL1.2") {
        std::ifstream file(path);
        require(static_cast<bool>(file), "OpenCL source " + path);
        std::string source((std::istreambuf_iterator<char>(file)), {});
        const char* pointer = source.c_str();
        int status = 0;
        auto program = create_program(context, 1, &pointer, nullptr, &status);
        checked(status, "program");
        programs.push_back(program);
        status = build_program(program, 1, &device, options.c_str(), nullptr, nullptr);
        if (status) {
            size_t bytes = 0;
            build_info(program, device, 0x1183, 0, nullptr, &bytes);
            std::string log(bytes, '\0');
            build_info(program, device, 0x1183, bytes, log.data(), nullptr);
            checked(status, log);
        }
        for (auto name : names) {
            auto kernel = create_kernel(program, name, &status);
            checked(status, name);
            kernels.emplace(name, kernel);
        }
    }

    Buffer buffer(size_t bytes, const void* source = nullptr) {
        int status = 0;
        auto memory = create_buffer(context, source ? 33 : 1, bytes, const_cast<void*>(source), &status);
        if (status) checked(status, "buffer allocation (" + std::to_string(bytes) + " bytes)");
        return Buffer(memory, release_buffer);
    }

    void write(const Buffer& memory, const void* source, size_t bytes, size_t offset = 0) {
        checked(copy_in(queue, memory.get(), 1, offset, bytes, source, 0, nullptr, nullptr), "upload");
    }

    void read(const Buffer& memory, void* target, size_t bytes) {
        checked(copy_out(queue, memory.get(), 1, 0, bytes, target, 0, nullptr, nullptr), "download");
    }

    void moveWithin(const Buffer& memory, size_t sourceOffset, size_t destOffset, size_t bytes) {
        checked(copy_buffer(queue, memory.get(), memory.get(), sourceOffset, destOffset,
                            bytes, 0, nullptr, nullptr), "compact uploaded frames");
    }

    void flush() { checked(flush_queue(queue), "flush"); }

    Buffer hostBuffer(size_t bytes) {
        int status = 0;
        constexpr Flags readWrite = 1, allocHostPtr = 16;
        auto memory = create_buffer(context, readWrite | allocHostPtr, bytes, nullptr, &status);
        return status ? buffer(bytes) : Buffer(memory, release_buffer);
    }

    auto mapRead(const Buffer& memory, size_t bytes) {
        const auto handle = memory.get();
        auto unmap = [this, handle](const void* data) {
            unmap_buffer(queue, handle, const_cast<void*>(data), 0, nullptr, nullptr);
        };
        int status = 0;
        constexpr Flags mapReadOnly = 1;
        auto data = map_buffer(queue, handle, 1, mapReadOnly, 0, bytes, 0, nullptr, nullptr, &status);
        return std::unique_ptr<const void, decltype(unmap)>(status ? nullptr : data, unmap);
    }

    Buffer zeros(size_t bytes) {
        auto memory = buffer(bytes);
        const uint8_t zero = 0;
        checked(fill_buffer(queue, memory.get(), &zero, 1, 0, bytes, 0, nullptr, nullptr), "fill");
        return memory;
    }

    Buffer upload(const cv::Mat& image) {
        require(image.isContinuous(), "Upload requires contiguous image");
        return buffer(image.total() * image.elemSize(), image.data);
    }

    cv::Mat read(const Buffer& buffer, cv::Size size, int type) {
        cv::Mat output(size, type);
        checked(copy_out(queue, buffer.get(), 1, 0, output.total() * output.elemSize(), output.data,
                         0, nullptr, nullptr), "download");
        return output;
    }

    template<class... Args>
    void call(const std::string& name, int width, int height, const Args&... arguments) {
        dispatch(name, width, height, 1, arguments...);
    }

    template<class... Args>
    void dispatch(const std::string& name, int width, int height, int depth, const Args&... arguments) {
        auto kernel = kernels.at(name);
        UInt index = 0;
        auto push = [&](auto value) {
            checked(set_argument(kernel, index++, sizeof(value), &value), name + " arguments");
        };
        (push(arg(arguments)), ...);
        const size_t size[] = {size_t(width), size_t(height), size_t(depth)};
        checked(enqueue(queue, kernel, depth > 1 ? 3 : 2, nullptr, size, nullptr, 0, nullptr, nullptr), name);
    }

    cv::Mat demosaic(const cv::Mat& raw, const std::array<float,108>& table) {
        const int w = raw.cols, h = raw.rows;
        auto source = upload(raw), result = buffer(size_t(w) * h * 6);
        auto coefficients = buffer(sizeof(table), table.data());
        call("demosaicFromUpackRaw", w/2, h/2, source, w, result, w*3, InverseWhite, 0.f, 1.f,
             float(White), coefficients, w, h);
        return read(result, raw.size(), CV_16UC3);
    }

    cv::Mat warp_cfa(const cv::Mat& raw, const cv::Matx33d& matrix) {
        if (matrix == cv::Matx33d::eye()) return raw;
        std::array<float,36> transforms{};
        for (int phase = 0; phase < 4; ++phase) {
            const cv::Matx33d map(2,0,phase%2, 0,2,phase/2, 0,0,1);
            const auto transform = map.inv()*matrix*map;
            std::copy_n(transform.val, 9, transforms.begin() + 9*phase);
        }
        auto source = upload(raw);
        auto result = buffer(raw.total()*2);
        auto coefficients = buffer(sizeof(transforms), transforms.data());
        call("warpCfa", raw.cols, raw.rows, source, result, coefficients, raw.cols, raw.rows);
        return read(result, raw.size(), raw.type());
    }

    cv::Mat grayscale(const Buffer& rgb, cv::Size size, float gain) {
        cv::Size half(size.width / 2, size.height / 2);
        auto gray = buffer(half.area());
        call("grayRgb", half.width, half.height, rgb, gray, size.width, gain);
        return read(gray, half, CV_8UC1);
    }

    Buffer warp(Buffer source, cv::Size size, const cv::Matx33d& matrix) {
        if (matrix == cv::Matx33d::eye()) return source;
        const int w = size.width, h = size.height;
        auto result = buffer(size_t(w) * h * 6);
        auto row = [&](int i) { return Float3{float(matrix(i,0)),float(matrix(i,1)),float(matrix(i,2))}; };
        call("warpLRgb", w, h, source, result, 3*w, w, h, row(0), row(1), row(2), w, h);
        return result;
    }

    Buffer repair(const Buffer& reference, Buffer frame, cv::Size size, const cv::Mat& g0, const cv::Mat& g1,
                   const cv::Mat& flow, float ratio, int& patch_count, float& motion_fraction) {
        const int w = size.width, h = size.height, dw = g0.cols, dh = g0.rows, fw = flow.cols, fh = flow.rows;
        const size_t pixels = size_t(dw) * dh;
        auto gray0 = upload(g0), gray1 = upload(g1), field = upload(flow);
        auto diff = buffer(pixels), grad = buffer(pixels), coarse = buffer(pixels), scratch = buffer(pixels);
        call("blurDiff", dw, dh, gray0, dw, gray1, dw, diff, dw, 2, dw, dh);
        call("sobel", dw, dh, gray0, grad, dw, dw, dh);
        call("getCoarseMotion", dw, dh, field, fw*2, fw, fh, float(dw)/fw, float(dh)/fh,
             diff, dw, grad, dw, .09f, .04f, coarse, dw, dw, dh);
        call("adaptiveErosion", dw, dh, coarse, scratch, dw, 2, .5f*255, dw, dh);
        call("adaptiveDilationGuide", dw, dh, scratch, coarse, dw, 3, .1f*255, dw, dh);
        auto mask = read(coarse, g0.size(), CV_8UC1);
        cv::bitwise_not(mask, mask);
        cv::Mat labels, stats, centroid;
        const int count = cv::connectedComponentsWithStats(mask, labels, stats, centroid, 8, CV_32S);
        std::vector<uint8_t> kept(count, 0);
        int area = 0;
        for (int label = 1; label < count; ++label) {
            const int samples = stats.at<int>(label, cv::CC_STAT_AREA);
            if (samples >= std::max(16, int(std::round(pixels*.00025)))) {
                kept[label] = 255;
                area += samples;
            }
        }
        motion_fraction = float(area) / pixels;
        if (!area) return frame;
        cv::parallel_for_(cv::Range(0, dh), [&](const cv::Range& range) {
            for (int y = range.start; y < range.end; ++y) {
                auto row = mask.ptr<uint8_t>(y);
                const auto ids = labels.ptr<int>(y);
                for (int x = 0; x < dw; ++x) row[x] = kept[ids[x]];
            }
        });
        auto motion = upload(mask), warp = buffer(size_t(w)*h*6), patches = zeros(pixels);
        call("blur", dw, dh, motion, scratch, dw, 2, dw, dh);
        call("warpFromFlowWithMotion", w, h, frame, warp, w*3, scratch, dw, dw, dh, field,
             fw*2, float(w)/fw, float(h)/fh, fw, fh, w, h);
        if (motion_fraction <= .4f) {
            for (int label = 1; label < count; ++label) {
                const int* box = stats.ptr<int>(label);
                if (!kept[label] || size_t(box[2]) * box[3] > pixels*.20) continue;
                int left = std::max(0, 2*box[0]-12), top = std::max(0, 2*box[1]-12);
                int right = std::min(w, 2*(box[0]+box[2])+12), bottom = std::min(h, 2*(box[1]+box[3])+12);
                patch(frame, warp, patches, field, gray0, gray1, w, h, fw, fh, left, top, right, bottom);
                ++patch_count;
            }
        }
        call("rebuildmat", w, h, reference, ratio, .90f, .08f, .40f, frame, warp,
             w*3, w, h, scratch, patches, dw, dw, dh);
        return frame;
    }

    cv::Mat merge(const std::vector<Buffer>& frames, cv::Size size, const std::vector<float>& gains) {
        const int w = size.width, h = size.height;
        const size_t pixels = size_t(w)*h;
        float unity[] = {1.f,1.f,1.f,1.f};
        auto luma = buffer(sizeof(unity), unity), out = buffer(pixels*6);
        const auto& a = frames[0];
        if (frames.size() == 1) {
            call("mergeEv0", w, h, a, gains[0], out, w*3, InverseWhite, 1.f, luma, 2, 2, 2, w, h);
            return read(out, size, CV_16UC3);
        }
        const auto& b = frames[1];
        auto temporary = buffer(pixels), m0 = buffer(pixels);
        call("getfusionmaskFromTwo", w, h, a, gains[0], b, gains[1], w*3, InverseWhite,
             .9f*gains[0], .98f*gains[0], .0125f, .17f, temporary, w, w, h);
        call("blur", w, h, temporary, m0, w, 2, w, h);
        if (frames.size() == 2) {
            call("mergeEv0N", w, h, a, gains[0], b, gains[1], out, w*3, InverseWhite, m0, w,
                 1.f, luma, 2, 2, 2, w, h);
        } else {
            const auto& c = frames[2];
            auto m1 = buffer(pixels);
            call("getfusionmaskFromThree", w, h, a, gains[0], b, gains[1], c, gains[2], w*3, InverseWhite,
                 .9f*gains[1], .98f*gains[1], .0125f, .17f, m0, temporary, w, w, h);
            call("blur", w, h, temporary, m1, w, 2, w, h);
            call("mergeEv0NM", w, h, a, gains[0], b, gains[1], c, gains[2], out, w*3, InverseWhite,
                 m0, m1, w, 1.f, luma, 2, 2, 2, w, h);
        }
        return read(out, size, CV_16UC3);
    }

private:
    void patch(const Buffer& frame, const Buffer& warp, const Buffer& mask, const Buffer& field,
               const Buffer& gray0, const Buffer& gray1, int w, int h, int fw, int fh,
               int left, int top, int right, int bottom) {
        const int rw = right-left, rh = bottom-top;
        const size_t count = size_t(rw)*rh;
        auto max_flow = zeros(4), field_box = buffer(count*8), a = buffer(count), b = buffer(count);
        auto sum = zeros(count*12), weights = zeros(count*4);
        call("patchMatch_calcBox", rw, rh, max_flow, field, float(w)/fw, float(h)/fh, 2*fw, fw, fh,
             mask, gray0, gray1, w/2, w/2, h/2, left, top, right, bottom, w, h,
             field_box, 2*rw, a, b, rw, rw, rh);
        std::minstd_rand rng(unsigned(left) + (unsigned(top) << 16) + 1);
        std::vector<int16_t> random(count*2);
        for (int pass = 0; pass < 4; ++pass) {
            for (auto& value : random) value = int16_t(rng() & 32767);
            auto random_device = buffer(random.size()*2, random.data());
            call("patchMatch_propagation", rw, rh, random_device, 2*rw, max_flow, pass%2, a, b, rw,
                 field_box, 2*rw, rw, rh);
        }
        call("patchMatch_reconstruction", rw, rh, frame, w*3, w, h, left, top, right, bottom,
             field_box, 2*rw, sum, 3*rw, weights, rw, rw, rh);
        call("patchMatch_fillwarp", rw, rh, warp, frame, w*3, w, h, left, top, right, bottom,
             sum, 3*rw, weights, rw, field_box, 2*rw, rw, rh);
    }

    template<class T> static T arg(const T& value) { return value; }
    static Handle arg(const Buffer& value) { return value.get(); }
};
}
