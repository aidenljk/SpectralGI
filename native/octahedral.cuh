#pragma once
// Octahedral directions for stored GI normals and fibre directions.
// Centre the 8-bit grid on 126. Halves and thirds land on exact
// integer codes, including the face and body diagonals of a cube.
template<unsigned Bits> SG unsigned octEncode(V n) {
    static_assert(Bits==8 || Bits==16);
    constexpr float top=Bits==8?252.f:65535.f;
    const float s=fabsf(n.x)+fabsf(n.y)+fabsf(n.z);
    float u=n.x/s,v=n.y/s;
    if(n.z<0.f) {
        const float x=(1.f-fabsf(v))*(u>=0.f?1.f:-1.f);
        v=(1.f-fabsf(u))*(v>=0.f?1.f:-1.f);
        u=x;
    }
    const unsigned x=unsigned(clampf((u*.5f+.5f)*top+.5f,0.f,top));
    const unsigned y=unsigned(clampf((v*.5f+.5f)*top+.5f,0.f,top));
    return x|(y<<Bits);
}
template<unsigned Bits> SG V octDecode(unsigned w) {
    static_assert(Bits==8 || Bits==16);
    constexpr unsigned mask=(1u<<Bits)-1u;
    constexpr float top=Bits==8?252.f:65535.f;
    const float u=float(w&mask)*(2.f/top)-1.f,v=float((w>>Bits)&mask)*(2.f/top)-1.f;
    V n=vec(u,v,1.f-fabsf(u)-fabsf(v));
    if(n.z<0.f) {
        n.x=(1.f-fabsf(v))*(u>=0.f?1.f:-1.f);
        n.y=(1.f-fabsf(u))*(v>=0.f?1.f:-1.f);
    }
    return unit(n);
}
