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
constexpr unsigned NRC_QUERY_CAPACITY = 1u << 20;   // deferred cache queries per frame

// One training sample: where, which way, and (after the path ends) the indirect radiance that left
// it (direct light at the vertex is always computed exactly by next-event estimation), divided by
// the vertex's reflectance (diffuse + specular albedo) so the network learns a smooth,
// texture-free quantity (reflectance factorization, as in the NRC paper). target holds the radiance
// accumulated before the vertex until the path finishes; throughput already includes the factor.
struct NrcRecord { float p[3], n[3], w[3], throughput[3], target[3]; };
// A path that ended into the cache: the batched inference pass adds weight * prediction to `pixel`.
struct NrcQuery { float p[3], n[3], w[3], weight[3]; unsigned pixel; };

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
// Forward pass over the MLP parameters M (= P + NRC_HASH_PARAMS, possibly a shared-memory copy);
// keeps hidden activations for training.
SG void nrcForwardMlp(const float* M, const float* in, float* h1, float* h2, float* out) {
    constexpr int W1 = NRC_W1 - NRC_HASH_PARAMS, B1 = NRC_B1 - NRC_HASH_PARAMS, W2 = NRC_W2 - NRC_HASH_PARAMS;
    constexpr int B2 = NRC_B2 - NRC_HASH_PARAMS, W3 = NRC_W3 - NRC_HASH_PARAMS, B3 = NRC_B3 - NRC_HASH_PARAMS;
#pragma unroll 1
    for (int j = 0; j < NRC_HIDDEN; ++j) {
        float s = M[B1 + j];
        for (int i = 0; i < NRC_INPUTS; ++i) s += M[W1 + i * NRC_HIDDEN + j] * in[i];
        h1[j] = fmaxf(s, 0.f);
    }
#pragma unroll 1
    for (int j = 0; j < NRC_HIDDEN; ++j) {
        float s = M[B2 + j];
        for (int i = 0; i < NRC_HIDDEN; ++i) s += M[W2 + i * NRC_HIDDEN + j] * h1[i];
        h2[j] = fmaxf(s, 0.f);
    }
    for (int k = 0; k < NRC_OUTPUTS; ++k) {
        float s = M[B3 + k];
        for (int i = 0; i < NRC_HIDDEN; ++i) s += M[W3 + i * NRC_OUTPUTS + k] * h2[i];
        out[k] = s;
    }
}
SG void nrcForward(const float* P, const float* in, float* h1, float* h2, float* out) {
    nrcForwardMlp(P + NRC_HASH_PARAMS, in, h1, h2, out);
}
#endif
