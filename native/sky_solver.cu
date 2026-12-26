// Deterministic sky transport. Run once per atmosphere, then reproject the
// solution when the altitude of the camera or sun changes.
#include "optics.cuh"
#include "atmosphere/transport.cuh"

namespace atmosphere {
constexpr int MAX_DIRECTIONS=512;
// One block owns one shell. The phase matrix depends only on its angular grid.
// Split scale updates into two barriers to avoid reading a neighbour's new value.
extern "C" __global__ void airBalance(Grid g) {
    __shared__ Direction nodes[MAX_DIRECTIONS];
    __shared__ Weight scale[MAX_DIRECTIONS];
    int h=blockIdx.x,d=threadIdx.x;
    nodes[d]=ordinate(g,h,d);
    scale[d]={1.f,1.f};
    __syncthreads();
    const Direction a=nodes[d];
    for(int pass=0;pass<12;pass++) {
        float r=0.f,m=0.f;
        for(int j=0;j<directions(g);j++) {
            const Direction b=nodes[j];
            Weight p=pairPhase(a,b);
            r+=b.weight*p.r*scale[j].r;
            m+=b.weight*p.m*scale[j].m;
        }
        const Weight w={sqrtf(scale[d].r/r),sqrtf(scale[d].m/m)};
        __syncthreads();
        scale[d]=w;
        __syncthreads();
    }
    int n=directions(g);
    for(int j=0;j<n;++j) {
        const Direction b=nodes[j];
        Weight p=pairPhase(a,b);
        g.matrix[(h*n+j)*n+d]={p.r*scale[d].r*scale[j].r*b.weight,p.m*scale[d].m*scale[j].m*b.weight};
    }
}

extern "C" __global__ void airDirect(Grid g) {
    const int i=blockIdx.x*blockDim.x+threadIdx.x;
    if(i>=cells(g)*directions(g)) return;
    const int cell=i/directions(g);
    F4 L=transport<true>(g,cell/g.suns,cell%g.suns,i%directions(g));
    g.first[i]=g.radiance[i]=L;
}
extern "C" __global__ void airPhase(Grid g) {
    const int h=blockIdx.x/g.suns,d=threadIdx.x;
    const int base=blockIdx.x*directions(g);
    __shared__ F4 field[MAX_DIRECTIONS];
    field[d]=solarSample(g,base+d,blockIdx.x%g.suns);
    __syncthreads();
    g.source[base+d]=convolve(g,groupGas(g),h,field,d);
    if(h==0 && d==0) g.irradiance[blockIdx.x]=incidentAtGround(g,blockIdx.x);
}
extern "C" __global__ void airBounce(Grid g) {
    const int i=blockIdx.x*blockDim.x+threadIdx.x;
    if(i>=cells(g)*directions(g)) return;
    const int cell=i/directions(g);
    F4 L=transport<false>(g,cell/g.suns,cell%g.suns,i%directions(g));
    g.radiance[i]=sum(L,g.first[i]);
}
extern "C" __global__ void airView(Grid g) {
    int x=blockIdx.x*blockDim.x+threadIdx.x,y=blockIdx.y*blockDim.y+threadIdx.y;
    if(x>=g.width || y>g.height+g.height/2) return;
    // The transport solve covers all emitter elevations. The Moon is
    // antipodal in the game, so its view has the opposite solar cosine
    // and azimuth. During twilight project both into the same samples.
    // A deep night costs one projection, with no extra angular volume.
    V moon{};
    float solar=1.f;
    if(g.moon>0.f) {
        const float step=470.f/(3*g.groups-1),nm=360.f+(3*g.group)*step;
        moon=vec(lunarIncident(g.columns,nm),lunarIncident(g.columns,nm+step),
                 lunarIncident(g.columns,nm+2.f*step));
        solar=twilightFade(g.sun);
    }
    const bool lowerView=y>=g.height;
    F4 value{};
    BoundaryLight ground{};
    #pragma unroll 1
    for(int k=solar>0.f?0:1;k<=(g.moon>0.f);++k) {
        BoundaryLight b{};
        const F4 incident=viewAt(g,x,y,lowerView?&b:nullptr,k?-1.f:1.f);
        const V gain=k?moon:gray(solar);
        value=sum(value,scale(incident,gain));
        if(lowerView) {
            ground.solar=sum(ground.solar,scale(b.solar,gain));
            ground.diffuse=sum(ground.diffuse,scale(b.diffuse,gain));
        }
    }
    if(lowerView) {
        const int i=(y-g.height)*g.width+x, n=g.width*(1+g.height/2);
        F4* lower=g.view+1+g.width*g.height*(1+g.groups);
        if(g.groups) lower[3*n+i*g.groups+g.group]=value;
        if(g.ground) {
            g.ground[i*g.groups+g.group]=ground.solar;
            g.ground[(n+i)*g.groups+g.group]=ground.diffuse;
        }
        F4 data[3]={value,ground.solar,ground.diffuse};
        #pragma unroll
        for(int k=0;k<3;++k) {
            const V rgb=g.groups?projectMoments(g.band,data[k]):color3(data[k]);
            F4& p=lower[i+n*k];
            p=four(g.group?color3(p)+rgb:rgb,0.f);
        }
        return;
    }
    const int i=y*g.width+x;
    if(g.groups && i<g.heights*directions(g)) finiteSource(g,i,moon,solar);
    const V rgb=g.groups?projectMoments(g.band,value):color3(value);
    if (g.groups) g.view[1+g.width*g.height+i*g.groups+g.group]=value;
    g.view[1+i]=four(g.group?color3(g.view[1+i])+rgb:rgb,0.f);
    if(i==0) {
        F4 diffuse=scale(groundIrradiance(g,g.sun),solar);
        if(g.moon>0.f) diffuse=sum(diffuse,scale(groundIrradiance(g,-g.sun),moon));
        if(g.groups) g.view[IRRADIANCE-DIFFUSE+g.group]=diffuse;
        const V E=g.groups?projectMoments(g.band,diffuse):color3(diffuse);
        g.view[0]=four(g.group?color3(g.view[0])+E:E,0.f);
    }
}

// The collimated beam can be much steeper in wavelength than diffuse
// skylight. Transmit the entire solar spectrum on its own 1 nm grid.
// All 471 rows use the same, uncoloured, spherical density columns.
SG float beamTransfer(V columns,V extinction) {
    return expf(-dot3(columns,extinction));
}
// A smooth lunar reflection envelope applied to the measured solar
// lines. Ratios of NIST Table 1 to TSIS-1 convolved to 3 nm, scaled
// for the game's night exposure. See tools/spectrum/lunar.py.
SG float lunarRatio(float nm) {
    constexpr float knots[]={449.7f,499.9f,550.f,600.2f,650.1f,702.8f,750.f};
    constexpr float ratio[]={1.12987f,1.23371f,1.38686f,1.51015f,1.64869f,1.76033f,1.83308f};
    // Linear extension at the violet and near-infrared ends.
    #pragma unroll
    for(int i=0;i<6;++i) {
        if(i==5 || nm<knots[i+1]) {
            const float f=(nm-knots[i])/(knots[i+1]-knots[i]);
            return .001f*(ratio[i]+(ratio[i+1]-ratio[i])*f);
        }
    }
    return 0.f;
}
// Compress the one-nanometre incident spectrum onto the linear basis
// of the cloud's wavelength knots. This includes the observer, the solar
// lines, the gas column above the deck and (at night) lunar reflectance.
// The angular projection is done once per sky, outside the ray march.
extern "C" __global__ void airDroplets(CloudOptics f,const F4* data,F4 axis) {
    using namespace cloudDrops;
    __shared__ V incident[wavelengths];
    const int k=threadIdx.x;
    if(k<wavelengths) {
        V sum=gray(0.f);
        const int start=f.ice?int(iceWavelength(k-1)-360.f)+1:k*5-4;
        const int end=f.ice?int(iceWavelength(k+1)-360.f):k*5+4;
        for(int i=max(0,start);i<=min(ONE_NM-1,end);++i) {
            const float basis=f.ice?fmaxf(0.f,1.f-fabsf(iceBand(360.f+i)-k)):1.f-.2f*fabsf(float(k*5-i));
            sum=sum+color3(data[MATCH+i])*(basis*data[BEAM+i].z);
        }
        incident[k]=sum;
    }
    __syncthreads();
    const int i=blockIdx.x*blockDim.x+k;
    if(i>=angles) return;
    V sum=gray(0.f);
    #pragma unroll 1
    for(int j=0;j<wavelengths;j++) sum=sum+incident[j]*f.table->phase[j][i];
    f.projected[i]=four(vec(fmaxf(0.f,sum.x),fmaxf(0.f,sum.y),fmaxf(0.f,sum.z)),0.f);
    if(i==0) f.projected[angles]=axis;
}

extern "C" __global__ void airKey(Grid g) {
    constexpr int BLOCK=512;
    __shared__ V sums[4][BLOCK];
    const int i=threadIdx.x;
    V eye=gray(0.f),deck=gray(0.f),soil=gray(0.f),moon=gray(0.f);
    if(i<ONE_NM) {
        const F4 m=g.columns[EXTINCTION+i];
        const V extinction=vec(m.x,m.y*aerosol550(g.turbidity),m.z);
        const V rgb=color3(g.columns[MATCH+i]);
        const float direct=g.sun<horizonCos(g.eye)?0.f:
                beamTransfer(solarColumns(g.columns,g.eye,g.sun),extinction);
        const float delta=g.groups==LIVE_GROUPS?m.w:g.columns[MATCH+i].w;
        const float ratio=g.sun<=0.f?lunarRatio(360.f+i):0.f;
        const float lunar=ratio*g.moon;
        const float overhead=g.moon>0.f?lunar*beamTransfer(solarColumns(g.columns,g.deck,-g.sun),extinction):
                g.sun<horizonCos(g.deck)?0.f:beamTransfer(solarColumns(g.columns,g.deck,g.sun),extinction);
        const float reflected=ratio>0.f?
                ratio*beamTransfer(solarColumns(g.columns,g.eye,-g.sun),extinction):0.f;
        g.key[LUNAR_LIGHT-KEY+i]={lunar,0.f,0.f,0.f};
        g.key[BEAM-KEY+i]={direct,delta,overhead,reflected};
        moon=rgb*reflected;
        eye=rgb*direct;
        deck=rgb*overhead;
        if(g.sun>0.f) soil=rgb*beamTransfer(solarColumns(g.columns,0.f,g.sun),extinction);
    }
    sums[0][i]=eye;
    sums[1][i]=deck;
    sums[2][i]=soil;
    sums[3][i]=moon;
    __syncthreads();
    for(int k=BLOCK/2;k>0;k/=2) {
        if(i<k) for(int j=0;j<4;++j) sums[j][i]=sums[j][i]+sums[j][i+k];
        __syncthreads();
    }
    if(i<4) {
        const V a=sums[i][0];
        g.key[i]=four(vec(fmaxf(0.f,a.x),fmaxf(0.f,a.y),fmaxf(0.f,a.z)),0.f);
    }
}
} // namespace atmosphere

#include "dome.cuh"
#include "atmosphere/stars.cuh"
// A few hundred directional queries at the end of a photo avoid
// transferring the entire cloud transmission map to the CPU.
extern "C" __global__ void airStars(SkyDome sky,F4* points,int count) {
    const int i=blockIdx.x*blockDim.x+threadIdx.x;
    if(i<count) points[i].w=stellar::through(sky,color3(points[i]));
}

#include "sea/transform.cuh"
#include "rain_storage.cuh"
