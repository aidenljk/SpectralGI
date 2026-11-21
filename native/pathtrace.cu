#include <optix.h>
#include <optix_device.h>
#include "optics.cuh"

extern "C" { __constant__ Params params; }
constexpr int GI=1, CAUSTICS=2, DISPERSION=4, DENOISE=8;
constexpr float FAR_RAY=320.f;
constexpr float PHOTON_SPAN=36.f;
constexpr float CELL=.24f;

struct Hit { float t; unsigned primitive,instance,uv; };
struct Surface { V point,normal,albedo; unsigned material; };
SG Hit trace(V o,V d,float limit=FAR_RAY,unsigned flags=OPTIX_RAY_FLAG_NONE) {
    unsigned t=__float_as_uint(-1.f),prim=0,inst=0,uv=0;
    if(params.scene) optixTrace(params.scene,o,d,.00015f,limit,0.f,255,flags,0,1,0,t,prim,inst,uv);
    return {__uint_as_float(t),prim,inst,uv};
}
extern "C" __global__ void __miss__trace() { optixSetPayload_0(__float_as_uint(-1.f)); }
extern "C" __global__ void __closesthit__trace() {
    float2 b=optixGetTriangleBarycentrics();
    optixSetPayload_0(__float_as_uint(optixGetRayTmax()));
    optixSetPayload_1(optixGetPrimitiveIndex());
    optixSetPayload_2(optixGetInstanceId());
    optixSetPayload_3(__float2uint_rn(sat(b.x)*65535.f) |
                     (__float2uint_rn(sat(b.y)*65535.f)<<16));
}
SG unsigned texel(float u,float v) {
    if(!params.atlas || params.atlasWidth<=0) return 0xffffffffu;
    int x=min(params.atlasWidth-1,max(0,int(u*params.atlasWidth)));
    int y=min(params.atlasHeight-1,max(0,int(v*params.atlasHeight)));
    return reinterpret_cast<const unsigned*>(params.atlas)[y*params.atlasWidth+x];
}
SG unsigned textureAt(const Quad& q,unsigned tri,float b,float c) {
    const Vertex &a=q.v[0], &v=q.v[1+tri], &w=q.v[2+tri];
    return texel(a.u+b*(v.u-a.u)+c*(w.u-a.u),a.v+b*(v.v-a.v)+c*(w.v-a.v));
}
extern "C" __global__ void __anyhit__trace() {
    unsigned i=optixGetPrimitiveIndex();
    const Quad& q=params.sections[optixGetInstanceId()][i>>1];
    if(kind(q.material)!=4) return;
    float2 b=optixGetTriangleBarycentrics();
    if((textureAt(q,i&1,b.x,b.y)>>24)<96) optixIgnoreIntersection();
}
SG Surface unpack(Hit h,V origin,V dir) {
    const Quad& q=params.sections[h.instance][h.primitive>>1];
    unsigned tri=h.primitive&1;
    const Vertex &a=q.v[0],&b=q.v[1+tri],&c=q.v[2+tri];
    float v=(h.uv&65535u)*(1.f/65535.f),w=(h.uv>>16)*(1.f/65535.f);
    V n=unit(cross3(position(b)-position(a),position(c)-position(a)));
    V albedo=gray(1.f);
    if(!dielectric(q.material)) {
        V tint=rgbaVertex(a.rgba)*(1.f-v-w)+rgbaVertex(b.rgba)*v+rgbaVertex(c.rgba)*w;
        albedo=linear(rgbaVertex(textureAt(q,tri,v,w))*tint);
    }
    return {origin+dir*h.t,n,albedo,q.material};
}
SG unsigned materialOf(Hit h) { return params.sections[h.instance][h.primitive>>1].material; }
SG V cameraOrigin() { return read3(params.camera); }
SG V sun() { return unit(read3(params.camera+14)); }
SG V sunIrradiance() { return vec(4.5f,4.12f,3.55f)*sat(params.camera[17]); }
SG V sky(V d,bool disc) {
    float daylight=sat(params.camera[17]), altitude=sat(d.y);
    V world=read3(params.camera+20);
    if(maximum(world)<.0001f) world=vec(.34f,.54f,.92f);
    V base=mix3(vec(.66f,.76f,.92f),world*.90f+gray(.10f),sqrtf(altitude));
    V radiance=base*(.030f+.94f*daylight);
    float mu=sat(dot3(d,sun()));
    if(d.y>-.015f && daylight>0.f) {
        radiance=radiance+vec(1.f,.83f,.62f)*(.12f*powf(mu,52.f)*daylight);
        if(disc && mu>.99994f)
            radiance=radiance+vec(14.f,11.8f,8.8f)*sat((mu-.99994f)*52000.f)*daylight;
    }
    return radiance;
}
SG V rayDirection(const float* cam,float px,float py) {
    float x=(2.f*px/params.width-1.f)*cam[12]*cam[13],y=(2.f*py/params.height-1.f)*cam[12];
    return unit(read3(cam+3)+read3(cam+6)*x+read3(cam+9)*y);
}

// Photons are sampled uniformly across a HORIZONTAL square. Each one carries
// E_perpendicular * abs(sun.y) * squareArea / photonCount units of flux.
SG V footprintCenter() {
    V eye=cameraOrigin(), f=read3(params.camera+3);
    return vec(floorf(eye.x+f.x*9.f),eye.y,floorf(eye.z+f.z*9.f));
}
SG float photonCoverage(V p) {
    if(!(params.flags&CAUSTICS) || params.photonGrid<=0 || sun().y<=.025f) return 0.f;
    V s=sun(), c=footprintCenter(), onPlane=p+s*((c.y-p.y)/s.y)-c;
    return sat((.5f*PHOTON_SPAN-fmaxf(fabsf(onPlane.x),fabsf(onPlane.z))-1.f)*.5f);
}
struct Chart { int axis,face,layer,u,v; float fu,fv,projected; };
SG Chart chart(V p,V n) {
    V a=vec(fabsf(n.x),fabsf(n.y),fabsf(n.z));
    int axis=a.y>=a.x && a.y>=a.z?1:a.x>=a.z?0:2;
    V eye=cameraOrigin();
    V coord=vec(p.x/CELL-floorf(eye.x/CELL),p.y/CELL-floorf(eye.y/CELL),p.z/CELL-floorf(eye.z/CELL));
    float u=component(coord,(axis+1)%3)-.5f,v=component(coord,(axis+2)%3)-.5f;
    int ix=__float2int_rd(u),iy=__float2int_rd(v);
    return {axis,axis*2+(component(n,axis)>0.f),__float2int_rd(component(coord,axis)+.5f),
            ix,iy,u-ix,v-iy,component(a,axis)};
}
SG unsigned cellKey(const Chart& c,int u,int v) {
    int x=c.layer+256,y=u+256,z=v+256;
    if(unsigned(x)>=512 || unsigned(y)>=512 || unsigned(z)>=512) return 0;
    return 1u+unsigned(x)+(unsigned(y)<<9)+(unsigned(z)<<18)+(unsigned(c.face)<<27);
}
SG PhotonCell* findCell(unsigned key,bool write) {
    if(!key) return nullptr;
    unsigned ix=hash32(key)&params.photonMask;
    for(int probe=0;probe<8;++probe) {
        PhotonCell* cell=params.photons+ix;
        unsigned stored=write?atomicCAS(&cell->key,0u,key):cell->key;
        if(stored==key || (!stored && write)) return cell;
        if(!stored) return nullptr;
        ix=(ix+1u)&params.photonMask;
    }
    return nullptr;
}
SG V photonFilter(V p,V n,V flux,bool deposit) {
    Chart c=chart(p,n);
    V total=gray(0.f);
    for(int y=0;y<2;++y) for(int x=0;x<2;++x) {
        PhotonCell* cell=findCell(cellKey(c,c.u+x,c.v+y),deposit);
        if(!cell) continue;
        float w=(x?c.fu:1.f-c.fu)*(y?c.fv:1.f-c.fv);
        if(deposit) {
            V f=flux*w;
            atomicAdd(&cell->r,f.x); atomicAdd(&cell->g,f.y); atomicAdd(&cell->b,f.z);
        } else total=total+vec(cell->r,cell->g,cell->b)*w;
    }
    return total*(c.projected/(CELL*CELL));
}
SG void followPhoton(V origin,V dir,Hit hit,Media media,V flux,int band,unsigned seed) {
    for(int bounce=0;bounce<9 && hit.t>0.f;++bounce) {
        Surface s=unpack(hit,origin,dir);
        flux=flux*beer(media.current,hit.t);
        if(!dielectric(s.material)) {
            if(bounce>0) photonFilter(s.point,dot3(dir,s.normal)<0.f?s.normal:-s.normal,flux,true);
            return;
        }
        Boundary b=boundary(media,s.material,dot3(dir,s.normal)<0.f);
        Interface f=interfaceAt(dir,s.normal,s.point,s.material,b,band,params.camera[18]);
        // Photon transport carries flux. Fresnel Russian roulette already weights
        // the branches; an eta-squared factor here would overlight a flat pool.
        if(random01(seed)<f.fresnel) dir=f.reflected;
        else { dir=f.refracted; media=b.next; }
        origin=offsetPoint(s.point,s.normal,dir);
        hit=trace(origin,dir);
    }
}
extern "C" __global__ void __raygen__photons() {
    uint3 id=optixGetLaunchIndex();
    if(!params.scene || params.photonGrid<=0 || !(params.flags&CAUSTICS) || sun().y<=.025f ||
       params.camera[17]<=.001f) return;
    int g=params.photonGrid;
    unsigned seed=hash32(id.x+g*id.y+0x9e3779b9u*(1u+unsigned(params.frame)&63u));
    V s=sun(),c=footprintCenter();
    V origin=c+vec(((id.x+random01(seed))/g-.5f)*PHOTON_SPAN,0,
                   ((id.y+random01(seed))/g-.5f)*PHOTON_SPAN)+s*122.f;
    V dir=-s;
    Hit h=trace(origin,dir,260.f);
    if(h.t<0.f || !dielectric(materialOf(h))) return;  // exclude unscattered sunlight
    V flux=sunIrradiance()*(s.y*(PHOTON_SPAN/g)*(PHOTON_SPAN/g));
    if(!(params.flags&DISPERSION)) { followPhoton(origin,dir,h,{0,0},flux,1,seed); return; }
    // Common random numbers and matched positions keep planar caustics neutral.
    followPhoton(origin,dir,h,{0,0},vec(flux.x,0,0),0,seed);
    followPhoton(origin,dir,h,{0,0},vec(0,flux.y,0),1,seed);
    followPhoton(origin,dir,h,{0,0},vec(0,0,flux.z),2,seed);
}

SG V sunVisibility(V p,V ng,V light,float mapped,Media medium) {
    V o=offsetPoint(p,ng,light);
    Hit h=trace(o,light);
    if(h.t<0.f) return gray(1.f);
    if(mapped>=.9999f || !dielectric(materialOf(h))) return gray(0.f);
    // Outside the photon footprint, or with caustics off, integrate a straight
    // shadow segment through glass. Blend ONLY this term in the transition ring.
    V transmission=gray(1.f-mapped);
    for(int i=0;i<8 && h.t>0;++i) {
        Surface s=unpack(h,o,light);
        if(!dielectric(s.material)) return gray(0.f);
        Boundary b=boundary(medium,s.material,dot3(light,s.normal)<0.f);
        transmission=transmission*beer(b.from,h.t);
        Interface f=interfaceAt(light,s.normal,s.point,s.material,b,1,params.camera[18]);
        transmission=transmission*(1.f-f.fresnel);
        medium=b.next;
        o=offsetPoint(s.point,s.normal,light);
        h=trace(o,light);
    }
    return h.t<0.f?transmission:gray(0.f);
}
SG V emitterLight(V p,V n,unsigned& seed) {
    if(params.emitterCount<1) return gray(0.f);
    float totalWeight=0.f,selectedWeight=1.f,distance=0.f;
    V selected=gray(0.f),direction=gray(0.f);
    // Resample four candidate area lights; the reservoir weight compensates
    // exactly for the uniform proposal over the resident emissive faces.
    for(int i=0;i<4;++i) {
        int at=min(params.emitterCount-1,int(random01(seed)*params.emitterCount));
        Emitter e=params.emitters[at];
        V delta=vec(e.x,e.y,e.z)-p;
        float d2=fmaxf(dot3(delta,delta),.006f);
        V d=delta*rsqrtf(d2);
        float cosA=sat(dot3(n,d)), cosB=sat(-(e.nx*d.x+e.ny*d.y+e.nz*d.z));
        V energy=linear(rgb24(e.rgb))*((5.f/PI)*cosA*cosB*e.area/(d2+.08f*e.area));
        float w=luminance(energy);
        totalWeight+=w;
        if(w>0.f && random01(seed)*totalWeight<w) {
            selected=energy; selectedWeight=w; distance=sqrtf(d2); direction=d;
        }
    }
    if(totalWeight==0.f || distance<.03f) return gray(0.f);
    Hit obstacle=trace(offsetPoint(p,n,direction),direction,fmaxf(.001f,distance-.025f),
                       OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT);
    return obstacle.t<0.f?selected*(totalWeight/selectedWeight*params.emitterCount*.25f):gray(0.f);
}
SG V directIrradianceOverPi(const Surface& s,V n,Media medium,unsigned& seed) {
    V light=sun(), E=gray(0.f);
    float area=photonCoverage(s.point);
    float cosine=sat(dot3(n,light));
    if(cosine>.0001f && params.camera[17]>.0001f)
        E=sunIrradiance()*sunVisibility(s.point,n,light,area,medium)*(cosine/PI);
    if(area>0.f) E=E+photonFilter(s.point,n,gray(0.f),false)*(area/PI);
    return E+emitterLight(s.point,n,seed);
}

// Iterative camera path. The only recursive transport is represented explicitly
// in this loop, keeping OptiX trace depth equal to one for every path length.
SG V walk(V o,V dir,Hit h,Media media,int band,unsigned seed,int steps,V* guideAlbedo=nullptr) {
    V radiance=gray(0.f),throughput=gray(1.f);
    int diffuseCount=0;
    bool delta=true;
    for(int i=0;i<steps;++i) {
        if(h.t<0.f) {
            radiance=radiance+throughput*sky(dir,delta)*beer(media.current,media.current?20.f:0.f);
            break;
        }
        Surface s=unpack(h,o,dir);
        bool front=dot3(dir,s.normal)<0.f;
        unsigned incident=media.current;
        if(dielectric(s.material) && kind(s.material)!=3 && !front && !incident) incident=s.material;
        throughput=throughput*beer(incident,h.t);
        if(dielectric(s.material)) {
            Boundary b=boundary(media,s.material,front);
            Interface f=interfaceAt(dir,s.normal,s.point,s.material,b,band,params.camera[18]);
            if(random01(seed)<f.fresnel) dir=f.reflected;
            else {
                dir=f.refracted; media=b.next;
                throughput=throughput*(f.eta*f.eta);  // camera paths transport radiance
            }
            delta=true;
        } else {
            V n=front?s.normal:-s.normal;
            if(guideAlbedo && !diffuseCount) *guideAlbedo=s.albedo;
            if(kind(s.material)==5 && (delta || !params.emitterCount))
                radiance=radiance+throughput*s.albedo*5.f;
            radiance=radiance+throughput*s.albedo*directIrradianceOverPi(s,n,media,seed);
            ++diffuseCount;
            if(!(params.flags&GI) || i+1>=steps) break;
            throughput=throughput*s.albedo;
            if(diffuseCount>=2) {
                float survive=clampf(maximum(throughput),.20f,.86f);
                if(random01(seed)>survive) break;
                throughput=throughput/survive;
            }
            dir=cosineDirection(n,seed);
            delta=false;
        }
        o=offsetPoint(s.point,s.normal,dir);
        h=trace(o,dir);
    }
    return radiance;
}
SG V fromBoundary(V p,V n,V dir,Media media,int band,unsigned seed,int steps,V* guideAlbedo=nullptr) {
    V o=offsetPoint(p,n,dir);
    return walk(o,dir,trace(o,dir),media,band,seed,steps,guideAlbedo);
}
extern "C" __global__ void __raygen__camera() {
    uint3 id=optixGetLaunchIndex();
    int at=id.y*params.width+id.x;
    V eye=cameraOrigin(),dir=rayDirection(params.camera,id.x+.5f,id.y+.5f);
    unsigned seed=hash32(at^hash32(unsigned(params.frame)+0x548de12u));
    float radius=params.camera[23]>0.f?params.camera[23]:FAR_RAY;
    float farClip=radius*1.75f;
    Hit h=trace(eye,dir,farClip);
    if(h.t<0.f) {
        params.sample[at]=four(sky(dir,true),0.f);
        params.guide[at]={0,0,0,0};
        if(params.albedo) params.albedo[at]=four(gray(1.f),0.f);
        return;
    }
    Surface first=unpack(h,eye,dir);
    Media medium={params.camera[19]>.5f?3u:0u,0u};
    V result;
    V guideAlbedo=first.albedo;
    int steps=max(2,min(12,params.bounces));
    if(!dielectric(first.material)) result=walk(eye,dir,h,medium,1,seed,steps);
    else {
        bool front=dot3(dir,first.normal)<0.f;
        Boundary b=boundary(medium,first.material,front);
        Interface green=interfaceAt(dir,first.normal,first.point,first.material,b,1,params.camera[18]);
        // Deterministically split this first interface. Tiny Fresnel probabilities
        // no longer produce rare, very bright reflections while the camera moves.
        V reflected=fromBoundary(first.point,first.normal,green.reflected,{b.from,medium.outer},1,seed,steps-1,
                                 green.fresnel>.999f && params.albedo?&guideAlbedo:nullptr);
        if(!(params.flags&DISPERSION)) {
            result=reflected*green.fresnel;
            if(green.fresnel<1.f)
                result=result+fromBoundary(first.point,first.normal,green.refracted,b.next,1,seed,steps-1,
                                           params.albedo?&guideAlbedo:nullptr)*
                              ((1.f-green.fresnel)*green.eta*green.eta);
        } else {
            float rgb[3];
            for(int k=0;k<3;++k) {
                Interface f=k==1?green:interfaceAt(dir,first.normal,first.point,first.material,b,k,params.camera[18]);
                float v=component(reflected,k)*f.fresnel;
                if(f.fresnel<1.f) {
                    V trans=fromBoundary(first.point,first.normal,f.refracted,b.next,k,seed,steps-1,
                                         k==1 && params.albedo?&guideAlbedo:nullptr);
                    v+=component(trans,k)*(1.f-f.fresnel)*f.eta*f.eta;
                }
                rgb[k]=v;
            }
            result=vec(rgb[0],rgb[1],rgb[2]);
        }
        result=result*beer(b.from,h.t);
    }
    V travel=dir*h.t;
    float edge=fmaxf(fabsf(travel.x),fmaxf(fabsf(travel.z),fabsf(travel.y)));
    float fade=sat((radius-edge)/fmaxf(4.f,radius*.42f));
    float coverage=fade*fade*(3.f-2.f*fade);
    if(params.albedo) params.albedo[at]=four(guideAlbedo,coverage);
    V normal=dot3(dir,first.normal)<0.f?first.normal:-first.normal;
    float guideClass=kind(first.material)==3?2.f:dielectric(first.material)?1.5f:1.f;
    params.sample[at]=four(result,coverage);
    params.guide[at]=four(normal*guideClass,h.t);
}

SG unsigned displayColor(V c,float alpha) {
    // Continuous filmic shoulder with a neutral white point followed by sRGB.
    float a[3]={c.x,c.y,c.z};
    unsigned out=__float2uint_rn(sat(alpha)*255.f)<<24;
    for(int i=0;i<3;++i) {
        float x=fmaxf(0.f,a[i])*.83f;
        float film=sat((x*(2.51f*x+.03f))/(x*(2.43f*x+.59f)+.14f));
        float gamma=film<=.0031308f?12.92f*film:1.055f*powf(film,1.f/2.4f)-.055f;
        out|=(__float2uint_rn(sat(gamma)*255.f)<<(8*i));
    }
    return out;
}
extern "C" __global__ void __raygen__resolve() {
    uint3 id=optixGetLaunchIndex();
    int at=id.y*params.width+id.x;
    F4 current=params.sample[at], guide=params.guide[at];
    V c=color3(current);
    if(guide.w<=0.f) {
        params.history[at]=four(c,0.f);
        if(!(params.flags&DENOISE)) params.output[at]=displayColor(c,0.f);
        return;
    }
    V n=color3(guide);
    float n2=dot3(n,n);
    float l=luminance(c),base=.12f+.4f*l;
    V sum=c;
    float total=1.f;
    // A cross-bilateral cross retains the block atlas texel edges. Only the
    // four immediate neighbors are fetched, even with invalid temporal history.
    for(int k=0;k<4;++k) {
        int x=int(id.x)+(k==0)-(k==1),y=int(id.y)+(k==2)-(k==3);
        if(unsigned(x)>=unsigned(params.width) || unsigned(y)>=unsigned(params.height)) continue;
        int i=y*params.width+x;
        F4 g=params.guide[i];
        if(fabsf(g.w-guide.w)>.055f+.011f*guide.w || fabsf(dot3(color3(g),n)-n2)>.10f) continue;
        V p=color3(params.sample[i]);
        float weight=.28f*base/(base+fabsf(luminance(p)-l));
        total+=weight; sum=sum+p*weight;
    }
    V filtered=sum/total;
    float count=1.f;
    if(params.historyValid) {
        V world=cameraOrigin()+rayDirection(params.camera,id.x+.5f,id.y+.5f)*guide.w;
        V old=world-read3(params.previous);
        float z=dot3(old,read3(params.previous+3));
        if(z>.01f) {
            float u=.5f+.5f*dot3(old,read3(params.previous+6))/(z*params.previous[12]*params.previous[13]);
            float v=.5f+.5f*dot3(old,read3(params.previous+9))/(z*params.previous[12]);
            int xp=__float2int_rd(u*params.width),yp=__float2int_rd(v*params.height);
            if(unsigned(xp)<unsigned(params.width) && unsigned(yp)<unsigned(params.height)) {
                int prev=yp*params.width+xp;
                F4 last=params.prevGuide[prev], hist=params.prevHistory[prev];
                float predicted=sqrtf(dot3(old,old));
                if(hist.w>0.f && fabsf(last.w-predicted)<(.035f+.006f*predicted) &&
                   fabsf(dot3(n,color3(last))-n2)<.07f) {
                    // Animated interfaces need a shorter history to follow moving
                    // caustics. At an unmoving QA phase the full history is useful.
                    bool movingWater=params.camera[18]!=params.previous[18] && n2>3.f;
                    float cap=movingWater?5.f:(n2>1.8f?14.f:24.f);
                    count=fminf(hist.w+1.f,cap);
                    filtered=mix3(color3(hist),filtered,1.f/count);
                }
            }
        }
    }
    params.history[at]=four(filtered,count);
    if(!(params.flags&DENOISE)) params.output[at]=displayColor(filtered,current.w);
}

extern "C" __global__ void __raygen__display() {
    uint3 id=optixGetLaunchIndex();
    int at=id.y*params.width+id.x;
    params.output[at]=displayColor(color3(params.sample[at]),params.albedo[at].w);
}
