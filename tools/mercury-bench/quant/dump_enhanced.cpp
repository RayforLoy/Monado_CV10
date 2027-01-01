#include "hg_image_ops.hpp"
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>
#include <filesystem>
#include <fstream>
#include <algorithm>

using namespace xrt::tracking::hand::mercury::imgops;
namespace fs = std::filesystem;

static constexpr size_t HEADER = 40, PAYLOAD = 615680, W = 640, H = 480;

int main(int argc, char **argv) {
    if (argc < 4) { std::fprintf(stderr, "usage: %s <outdir> <max_per_clip> <clip...>\n", argv[0]); return 1; }
    fs::path outdir = argv[1];
    int max_per = std::atoi(argv[2]);
    fs::create_directories(outdir);
    for (int a = 3; a < argc; a++) {
        fs::path clip = argv[a];
        std::ifstream fin(clip, std::ios::binary);
        if (!fin) { std::fprintf(stderr, "cannot open %s\n", clip.c_str()); continue; }
        std::string base = clip.stem().string();
        std::vector<uint8_t> hdr(HEADER), payload(PAYLOAD);
        std::vector<uint8_t> blur(W*H), enh(W*H), in160(160*160);
        std::vector<float> detf(160*160);
        int kept = 0, bright_idx = 0;
        long frame_no_counter = 0;
        while (fin.read(reinterpret_cast<char*>(hdr.data()), HEADER)) {
            if (!fin.read(reinterpret_cast<char*>(payload.data()), PAYLOAD)) break;
            uint16_t exp = 0; std::memcpy(&exp, hdr.data()+36, 2);
            frame_no_counter++;
            if (exp < 500) continue;
            int bi = bright_idx++;
            if (max_per > 0 && kept >= max_per) break;
            for (int eye = 0; eye < 2; eye++) {
                // unpack rows
                std::vector<uint8_t> raw(W*H), enh2(W*H), blur2(W*H);
                for (int r = 0; r < H; r++) std::memcpy(&raw[r*W], payload.data() + (size_t)r*W*2 + eye*W, W);
                median_blur_3(raw.data(), blur2.data(), W, H);
                clahe(blur2.data(), enh2.data(), W, H, 8, 8, 3.0f);
                char name[512];
                std::snprintf(name, sizeof(name), "%s_%04d_%c.gray", base.c_str(), bi, eye==0?'L':'R');
                std::ofstream fo(outdir / name, std::ios::binary);
                fo.write(reinterpret_cast<const char*>(enh2.data()), W*H);
                // det input for left eye only (orientation 0, enhance=false since already enhanced)
                if (eye == 0) {
                    Affine2x3 gb;
                    prepare_detector_input(enh2.data(), W, H, W, 0, false, in160.data(), detf.data(), 160, 160, &gb);
                    std::snprintf(name, sizeof(name), "%s_%04d_L_det.f32", base.c_str(), bi);
                    std::ofstream fd(outdir / name, std::ios::binary);
                    fd.write(reinterpret_cast<const char*>(detf.data()), detf.size()*sizeof(float));
                }
            }
            kept++;
        }
        std::fprintf(stderr, "%s: bright=%d kept=%d\n", base.c_str(), bright_idx, kept);
    }
    return 0;
}
