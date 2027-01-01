#pragma once
// One table lookup per 16x16 material page. Words are offsets, never truncated RGBA.
// Bits 0, 1 and 6 select paging for spec, normal, and albedo. Bits 2..5
// hold log2(width) for power-of-two atlases up to the 32768 texel limit.
namespace materialPage {
constexpr unsigned Albedo=64u;
#if defined(__CUDACC__) || defined(__CUDACC_RTC__)
__host__ __device__
#endif
inline unsigned read(const unsigned* map,unsigned pixel,unsigned layout,unsigned plane) {
    if (!(layout&plane)) return map[pixel];
    const unsigned shift=(layout>>2)&15u;
    const unsigned x=pixel&((1u<<shift)-1), y=pixel>>shift;
    const unsigned table=((y>>4)<<(shift-4))+(x>>4);
    return map[map[table]+((y&15u)<<4)+(x&15u)];
}
}
