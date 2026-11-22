#pragma once
// Neural radiance cache (experimental, real-time only). Instant-NGP style multiresolution hash
// encoding of absolute world position, plus surface normal and view direction, feeds a small MLP
// that predicts the radiance leaving a surface point. Shared by the path tracer (inference) and the
// training kernels in nrc.cu. All parameters live in one float array.
#ifndef SG
#define SG static __forceinline__ __device__
#endif

constexpr int NRC_LEVELS = 8, NRC_FEATURES = 2, NRC_TABLE = 1 << 15;
constexpr int NRC_INPUTS = NRC_LEVELS * NRC_FEATURES + 6, NRC_HIDDEN = 32, NRC_OUTPUTS = 3;
constexpr int NRC_HASH_PARAMS = NRC_LEVELS * NRC_TABLE * NRC_FEATURES;
constexpr int NRC_W1 = NRC_HASH_PARAMS, NRC_B1 = NRC_W1 + NRC_INPUTS * NRC_HIDDEN;
constexpr int NRC_W2 = NRC_B1 + NRC_HIDDEN, NRC_B2 = NRC_W2 + NRC_HIDDEN * NRC_HIDDEN;
constexpr int NRC_W3 = NRC_B2 + NRC_HIDDEN, NRC_B3 = NRC_W3 + NRC_HIDDEN * NRC_OUTPUTS;
constexpr int NRC_PARAMS = NRC_B3 + NRC_OUTPUTS, NRC_MLP = NRC_PARAMS - NRC_HASH_PARAMS;
constexpr unsigned NRC_CAPACITY = 1u << 16;   // training records per frame

// One training sample: where, which way, and (after the path ends) the radiance that left it.
// target holds the radiance accumulated before the vertex until the path finishes.
struct NrcRecord { float p[3], n[3], w[3], throughput[3], target[3]; };

#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
// Cell size of level l: 4 blocks down to ~0.13 blocks.
SG float nrcCell(int level) { return 4.f * exp2f(-.7f * level); }
SG unsigned nrcHash(int x, int y, int z, int level) {
    unsigned h = unsigned(x) * 73856093u ^ unsigned(y) * 2654435761u ^ unsigned(z) * 805459861u ^ unsigned(level) * 2246822519u;
    return h & unsigned(NRC_TABLE - 1);
}
// Corner `c` (0..7) of the level cell around p: table index and trilinear weight.
SG void nrcCorner(const float* p, int level, int c, unsigned& index, float& weight) {
    float s = 1.f / nrcCell(level);
    float fx = p[0] * s, fy = p[1] * s, fz = p[2] * s;
    int x = int(floorf(fx)), y = int(floorf(fy)), z = int(floorf(fz));
    float ax = fx - x, ay = fy - y, az = fz - z;
    int dx = c & 1, dy = (c >> 1) & 1, dz = c >> 2;
    weight = (dx ? ax : 1.f - ax) * (dy ? ay : 1.f - ay) * (dz ? az : 1.f - az);
    index = (unsigned(level) * NRC_TABLE + nrcHash(x + dx, y + dy, z + dz, level)) * NRC_FEATURES;
}
SG void nrcEncode(const float* P, const float* p, const float* n, const float* w, float* in) {
#pragma unroll 1
    for (int l = 0; l < NRC_LEVELS; ++l) {
        float f0 = 0.f, f1 = 0.f;
#pragma unroll 1
        for (int c = 0; c < 8; ++c) {
            unsigned i; float k;
            nrcCorner(p, l, c, i, k);
            f0 += k * P[i]; f1 += k * P[i + 1];
        }
        in[2 * l] = f0; in[2 * l + 1] = f1;
    }
    for (int i = 0; i < 3; ++i) { in[16 + i] = n[i]; in[19 + i] = w[i]; }
}
// Forward pass; keeps hidden activations for training.
SG void nrcForward(const float* P, const float* in, float* h1, float* h2, float* out) {
#pragma unroll 1
    for (int j = 0; j < NRC_HIDDEN; ++j) {
        float s = P[NRC_B1 + j];
        for (int i = 0; i < NRC_INPUTS; ++i) s += P[NRC_W1 + i * NRC_HIDDEN + j] * in[i];
        h1[j] = fmaxf(s, 0.f);
    }
#pragma unroll 1
    for (int j = 0; j < NRC_HIDDEN; ++j) {
        float s = P[NRC_B2 + j];
        for (int i = 0; i < NRC_HIDDEN; ++i) s += P[NRC_W2 + i * NRC_HIDDEN + j] * h1[i];
        h2[j] = fmaxf(s, 0.f);
    }
    for (int k = 0; k < NRC_OUTPUTS; ++k) {
        float s = P[NRC_B3 + k];
        for (int i = 0; i < NRC_HIDDEN; ++i) s += P[NRC_W3 + i * NRC_OUTPUTS + k] * h2[i];
        out[k] = s;
    }
}
#endif
