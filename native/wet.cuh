#pragma once
// A thin water layer on exposed surfaces. The height variation and drainage are in world units,
// not UVs: adjacent quads and texture repeats cannot create a seam in the same puddle.
namespace wet {
SG float randomCell(int x,int z) {
    const unsigned key=unsigned(x)*0xc2b2ae35u ^ unsigned(z)*0x85ebca6bu;
    return float(hash32(key)>>8)*(1.f/16777216.f);
}
SG float lattice(float x,float z,int frequency,V* slope) {
    const int i=int(floorf(x)),j=int(floorf(z)),mask=1024*frequency-1;
    const float a=smooth01(x-i),b=smooth01(z-j);
    const float ll=randomCell(i&mask,j&mask),rl=randomCell((i+1)&mask,j&mask);
    const float lh=randomCell(i&mask,(j+1)&mask),rh=randomCell((i+1)&mask,(j+1)&mask);
    const float row0=(1.f-a)*ll+a*rl,row1=(1.f-a)*lh+a*rh;
    if(slope) {
        const float u=x-i,v=z-j;
        *slope=vec(((rl-ll)*(1.f-b)+(rh-lh)*b)*u*(1.f-u),0.f,
                   (row1-row0)*v*(1.f-v))*(6.f*frequency);
    }
    return row0*(1.f-b)+row1*b;
}
SG float patch(const WaveField& f,V p,int frequency,V* slope=nullptr) {
    // Power-of-two lattices make the result invariant under floating origin rebasing.
    const float x=(p.x+f.driftX+float(f.cellX&1023))*frequency;
    const float z=(p.z+f.driftZ+float(f.cellZ&1023))*frequency;
    return lattice(x,z,frequency,slope);
}
// Interpolate only over the connected height. Renormalizing the
// weights keeps a wall or the lip of a pond out of the footprint.
SG float storage(const SurfaceGrid& g,V p) {
    if(!g.retained || !g.columns) return 1.f;
    const float x=p.x-g.x-.5f,z=p.z-g.z-.5f;
    const int ix=int(floorf(x)),iz=int(floorf(z));
    const float u=smooth01(x-ix),v=smooth01(z-iz);
    float sum=0.f,weight=0.f;
    for(int k=0;k<4;k++) {
        const int a=ix+(k&1),b=iz+(k>>1);
        if(unsigned(a)>=unsigned(g.width) || unsigned(b)>=unsigned(g.height)) continue;
        const int i=b*g.width+a;
        if(!g.retained[i] || fabsf(g.columns[i].roof-p.y)>.075f) continue;
        const float w=(k&1?u:1.f-u)*(k&2?v:1.f-v);
        sum+=w*float(g.retained[i]);
        weight+=w;
    }
    return weight>1.e-5f?(1.f/64.f)*sum/weight:1.f;
}
SG V adjust(const Surface& s,float u,float v,V value,V source) {
    if(!graphics::active(params.shaders,graphics::RainFilm)) return value;
    auto in=graphics::materialInputs(s,u,v);
    in.tag=float(s.tag);
    in.value=value;
    in.source=source;
    return graphics::bound(graphics::evaluate(params.shaders,graphics::RainFilm,in),0.f,1.f);
}
SG_OPTICAL void apply(Surface& s,unsigned spec,float u,float v) {
    const WaveField& f=params.waves;
    const V p=s.point,n=s.ng;
    const float wet=f.climate?f.climate->weight(climate::Rain,p.x,p.y,p.z):1.f;
    const float water=wet*sat(params.camera[C_WET]);
    // Skip overhangs, solids under water, internal faces and sheltered surfaces.
    if (water<=0.f || s.metal || n.y<-.04f || !openToRain(f.surface,p+n*.024f)) return;
    if(s.leaf) {
        // The top spray catches rain on inclined blades. Keep the measured
        // two-sided split below the coating. Waxy cutouts cannot form a
        // continuous puddle or wick water like a porous block.
        if(n.y<.5f) return;
        const float projection=sat(fabsf(s.ns.y));
        const float beads=.33f*patch(f,p,4)+.67f*patch(f,p,16);
        const float cover=sat(water*(.16f+.84f*projection)*(.35f+1.3f*beads));
        const float film=adjust(s,u,v,vec(0.f,cover,0.f),vec(1.f,0.f,water)).y;
        s.coat=static_cast<unsigned char>(255.f*film+.5f);
        return;
    }
    const unsigned b=(spec>>16)&255;
    const float pore=b<65u?b*(1.f/64.f):.58f;
    const float slope=smooth01((n.y-.48f)*1.92f);
    // Retain some direct wetting even on a rapidly draining rim.
    // Pooling amplifies incident rain only over a wet, exposed top.
    const float stored=slope>0.f?storage(f.surface,p):1.f;
    const float flow=water*(.21f+.79f*slope)*(1.f+.68f*slope*clampf(stored-1.f,-1.f,1.5f));
    const float low=.72f*patch(f,p,1)+.21f*patch(f,p,4)+.07f*patch(f,p,16);
    const float depth=flow-.53f*pore+.49f*(low-.5f);
    float soak=sat(flow*(.69f+1.25f*pore));
    float pool=slope*smooth01((depth-.58f)*4.5f);
    float film=sat(.55f*flow*(1.f-pore)+pool*.86f);
    // Calibration follows dry material edits and the weather and roof tests.
    const V result=adjust(s,u,v,vec(soak,film,pool),vec(stored,pore,water));
    soak=result.x; film=result.y; pool=result.z;
    // Rough, porous substrates darken as water replaces air in their pores. Preserve hue.
    s.albedo=s.albedo*(gray(1.f)-(gray(1.f)-s.albedo)*(soak*(.105f+.56f*pore)));
    // Saturated yarns clump. Leave a fraction of the original pile
    // exposed and apply the water film to both components.
    if(s.layer.sheen()>0.f) s.layer.share*=1.f-.85f*soak;
    s.coat=static_cast<unsigned char>(255.f*film+.5f);
    if (pool>0.f && n.y>.9f) {
        // Level water bridges the underlying relief. Raindrop rings use the identical phase field
        // as adjacent open water, with shorter optical excursions in a shallow puddle.
        Slopes ripples{};
        rainRipples<false>(ripples,p,f);
        const V free=unit(n-vec(ripples.x,0.f,ripples.z)*.56f);
        s.ns=unit(mix3(s.ns,free,.90f*pool));
    }
}
} // namespace wet
