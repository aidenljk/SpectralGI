// Neural radiance cache training (experimental): one thread per training record. MLP gradients are
// reduced per warp and per block in shared memory before one global atomic per parameter and block;
// hash-table gradients go straight to their (sparse) entries. Adam then updates every parameter
// and clears the gradients for the next frame.
#include "nrc.cuh"

__device__ __forceinline__ float warpSum(float v) {
    for (int o = 16; o > 0; o >>= 1) v += __shfl_xor_sync(0xffffffffu, v, o);
    return v;
}

// scale: the current exposure (display units per radiance unit). Targets and predictions are in display units, so
// the relative loss's floor (.01) is 1% of display white at any light level (in raw radiance a night scene lay far
// below it and the cache predicted moonlight in unlit rooms).
extern "C" __global__ void nrcTrain(const float* P, float* G, const NrcRecord* records, const unsigned* count, unsigned* valid, float scale) {
    // The grid covers the record capacity; blocks past this frame's records leave at once.
    if (blockIdx.x * blockDim.x >= min(*count, NRC_CAPACITY)) return;
    __shared__ float g[NRC_MLP];
    for (int i = threadIdx.x; i < NRC_MLP; i += blockDim.x) g[i] = 0.f;
    __syncthreads();
    const unsigned r = blockIdx.x * blockDim.x + threadIdx.x;
    const unsigned total = min(*count, NRC_CAPACITY);
    bool active = r < total;
    float in[NRC_INPUTS], h1[NRC_HIDDEN], h2[NRC_HIDDEN], out[NRC_OUTPUTS], d[NRC_OUTPUTS];
    float dh2[NRC_HIDDEN], dh1[NRC_HIDDEN];
    NrcRecord rec{};
    if (active) {
        rec = records[r];
        active = rec.throughput[0] + rec.throughput[1] + rec.throughput[2] > 0.f;
        // Only non-finite or negative targets are rejected: dropping bright samples would bias the cache low.
        for (int k = 0; k < 3; ++k) active = active && isfinite(rec.target[k]) && rec.target[k] >= 0.f;
    }
    // Readiness counts only records that pass these checks (saturating, read by the camera pass).
    const int accepted = __syncthreads_count(active);
    if (threadIdx.x == 0 && accepted > 0 && *valid < (1u << 30)) atomicAdd(valid, unsigned(accepted));
    if (active) {
        nrcEncode(P, rec.p, rec.n, rec.w, in);
        nrcForward(P, in, h1, h2, out);
        // Relative L2 loss (o - y)^2 / (sg(o)^2 + .01), averaged over the batch.
        for (int k = 0; k < 3; ++k) d[k] = 2.f * (out[k] - scale * rec.target[k]) / ((out[k] * out[k] + .01f) * float(total));
    } else {
        for (int k = 0; k < NRC_INPUTS; ++k) in[k] = 0.f;
        for (int k = 0; k < NRC_HIDDEN; ++k) { h1[k] = 0.f; h2[k] = 0.f; }
        for (int k = 0; k < 3; ++k) d[k] = 0.f;
    }
    const int lane = threadIdx.x & 31;
    // Output layer.
    for (int i = 0; i < NRC_HIDDEN; ++i) {
        float s = 0.f;
        for (int k = 0; k < 3; ++k) {
            float v = warpSum(h2[i] * d[k]);
            if (lane == 0) atomicAdd(&g[NRC_W3 - NRC_HASH_PARAMS + i * 3 + k], v);
            s += P[NRC_W3 + i * 3 + k] * d[k];
        }
        dh2[i] = h2[i] > 0.f ? s : 0.f;
    }
    for (int k = 0; k < 3; ++k) { float v = warpSum(d[k]); if (lane == 0) atomicAdd(&g[NRC_B3 - NRC_HASH_PARAMS + k], v); }
    // Second hidden layer.
    for (int i = 0; i < NRC_HIDDEN; ++i) dh1[i] = 0.f;
    for (int j = 0; j < NRC_HIDDEN; ++j) {
        float v = warpSum(dh2[j]);
        if (lane == 0) atomicAdd(&g[NRC_B2 - NRC_HASH_PARAMS + j], v);
    }
    for (int i = 0; i < NRC_HIDDEN; ++i) {
        float s = 0.f;
        for (int j = 0; j < NRC_HIDDEN; ++j) {
            float v = warpSum(h1[i] * dh2[j]);
            if (lane == 0) atomicAdd(&g[NRC_W2 - NRC_HASH_PARAMS + i * NRC_HIDDEN + j], v);
            s += P[NRC_W2 + i * NRC_HIDDEN + j] * dh2[j];
        }
        dh1[i] = h1[i] > 0.f ? s : 0.f;
    }
    // First hidden layer and the gradient reaching the encoded features.
    for (int j = 0; j < NRC_HIDDEN; ++j) {
        float v = warpSum(dh1[j]);
        if (lane == 0) atomicAdd(&g[NRC_B1 - NRC_HASH_PARAMS + j], v);
    }
    float din[NRC_LEVELS * NRC_FEATURES];
    for (int i = 0; i < NRC_INPUTS; ++i) {
        float s = 0.f;
        for (int j = 0; j < NRC_HIDDEN; ++j) {
            float v = warpSum(in[i] * dh1[j]);
            if (lane == 0) atomicAdd(&g[NRC_W1 - NRC_HASH_PARAMS + i * NRC_HIDDEN + j], v);
            s += P[NRC_W1 + i * NRC_HIDDEN + j] * dh1[j];
        }
        if (i < NRC_LEVELS * NRC_FEATURES) din[i] = s;
    }
    if (active) {
        for (int l = 0; l < NRC_LEVELS; ++l)
            for (int c = 0; c < 8; ++c) {
                unsigned idx; float k;
                nrcCorner(rec.p, l, c, idx, k);
                if (k > 0.f) { atomicAdd(G + idx, k * din[2 * l]); atomicAdd(G + idx + 1, k * din[2 * l + 1]); }
            }
    }
    __syncthreads();
    for (int i = threadIdx.x; i < NRC_MLP; i += blockDim.x) if (g[i] != 0.f) atomicAdd(G + NRC_HASH_PARAMS + i, g[i]);
}

// Batched cache inference for paths that ended into the cache: MLP weights in shared memory, one
// thread per query, result added to the pixel's raw radiance and (with DLSS) its colour surface.
// The camera pass queues at most one query per pixel, so no two threads touch the same pixel.
struct Rgba { float x, y, z, w; };
extern "C" __global__ void nrcInfer(const float* P, const NrcQuery* queries, const unsigned* count, Rgba* sample,
                                    unsigned long long color, int width, int height, float limit, float scale) {
    const unsigned total = min(*count, NRC_QUERY_CAPACITY);
    if (blockIdx.x * blockDim.x >= total) return;
    __shared__ float m[NRC_MLP];
    for (int i = threadIdx.x; i < NRC_MLP; i += blockDim.x) m[i] = P[NRC_HASH_PARAMS + i];
    __syncthreads();
    const unsigned i = blockIdx.x * blockDim.x + threadIdx.x;
    if (i >= total) return;
    const NrcQuery q = queries[i];
    float in[NRC_INPUTS], h1[NRC_HIDDEN], h2[NRC_HIDDEN], out[3], c[3];
    nrcEncode(P, q.p, q.n, q.w, in);
    nrcForwardMlp(m, in, h1, h2, out);
    for (int k = 0; k < 3; ++k) { float v = q.weight[k] * fmaxf(out[k], 0.f) / scale; c[k] = isfinite(v) ? v : 0.f; }
    if (sample) { Rgba& s = sample[q.pixel]; s.x += c[0]; s.y += c[1]; s.z += c[2]; }
    if (color) {
        // The DLSS colour surface is stored top down (NGX convention).
        const int x = int(q.pixel % unsigned(width)), y = height - 1 - int(q.pixel / unsigned(width));
        float4 v = surf2Dread<float4>(color, x * 16, y);
        // (the DLSS colour input is pre-exposed by the same scale: host.cpp dlssPreExposure)
        v.x = fminf(v.x + c[0] * scale, limit * scale); v.y = fminf(v.y + c[1] * scale, limit * scale);
        v.z = fminf(v.z + c[2] * scale, limit * scale);
        surf2Dwrite(v, color, x * 16, y);
    }
}

// Adam (beta1 .9, beta2 .99); sparse for hash entries that received no gradient this frame.
extern "C" __global__ void nrcAdam(float* P, float* G, float* M, float* V, float rate, float bias1, float bias2) {
    const int i = blockIdx.x * blockDim.x + threadIdx.x;
    if (i >= NRC_PARAMS) return;
    float g = G[i];
    G[i] = 0.f;
    if (!isfinite(g)) return;
    if (g == 0.f && i < NRC_HASH_PARAMS) return;
    float m = M[i] = .9f * M[i] + .1f * g;
    float v = V[i] = .99f * V[i] + .01f * g * g;
    float step = rate * (m / bias1) / (sqrtf(v / bias2) + 1e-15f);
    // Small weight decay on the MLP keeps the network from drifting while it adapts online.
    if (i >= NRC_HASH_PARAMS) step += rate * 1e-4f * P[i];
    if (isfinite(step)) P[i] -= step;
}
