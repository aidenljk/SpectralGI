// A straight transmission is not a connectable vertex, but the first
// filter still delimits the atmosphere on the camera segment.
#include "../../native/optics.cuh"
#include "../../native/spectrum.cuh"
#include "../../native/graphics_eval.cuh"
#include <vector>
#include <ctime>
static Params params{};
#include "../../native/scene.cuh"
#include "../../native/offline.cuh"
#include "../../native/bdpt.cuh"
#include <cassert>
#include <cstdio>

namespace {
struct Filters {
    int layers;
    Hit closest(V o,V d,float limit,bool,bool=false) const {
        float nearest=limit;
        for(int i=0;i<layers;++i) {
            const float t=((50.f+90.f*i)-o.z)/d.z;
            if(t>1.e-5f && t<nearest) nearest=t;
        }
        return {nearest<limit?nearest:-1.f,0u,0u,0u};
    }
};
struct Stream {
    float next() {return .99f;} // transmit a white filter at normal incidence
    unsigned seed() {return 501;}
};
}
int main() {
    OfflineParams off{};
    params.offline=&off;
    off.strict=1;
    params.width=params.height=128;
    Quad film{};
    film.material=7u;
    film.v[1].x=1; film.v[2].x=film.v[2].y=1; film.v[3].y=1;
    for(auto& vertex:film.v) vertex.rgba=0xffffffffu;
    const Quad* sections[]={&film};
    params.sections=sections;
    auto* c=params.camera;
    c[1]=64.f; c[5]=1.f; c[6]=1.f; c[10]=1.f;
    c[12]=.5f; c[13]=1.f;
    c[C_SUN+1]=1.f; c[C_TURBIDITY]=3.f;
    std::vector<F4> sky(atmosphere::storage(true));
    params.sky.map=params.sky.columns=sky.data();
    params.sky.width=params.sky.height=1;
    for(int i=0;i<atmosphere::ONE_NM;++i)
        sky[atmosphere::EXTINCTION+i]={.36f,.3f,0.f,0.f};
    const V eye=cameraOrigin(),view=vec(0,0,1);
    const auto w=balancedPacket(.4f);
    bidir::Camera cam; cam.init();
    Stream rng;
    for(int layers=0;layers<=3;++layers) {
        const Filters tracer{layers};
        bidir::State camera{};
        camera.o=eye; camera.d=view; camera.look=true;
        camera.w=w; camera.len=1; camera.beta=sp(1.f);
        bidir::Hitinfo hit{};
        V source{};
        c[C_FEATURES]=AERIAL_PERSPECTIVE;
        const auto event=bidir::advance<true>(tracer,camera,rng,hit,&source);
        assert(event==bidir::ESCAPE);
        const SP nearT=atmosphere::foreground(view,50.f,w,false).through;
        float err=0.f;
        for(int k=0;k<NW;++k)
            err=fmaxf(err,fabsf(camera.beta.v[k]-(layers?nearT.v[k]:1.f)));
        bidir::State light{};
        light.w=w; light.beta=sp(1.f); light.len=1; light.light=true;
        bidir::Hitinfo vertex{};
        vertex.medium=vertex.sc.medium=true;
        vertex.p=eye+view*500.f; vertex.sc.wo=view;
        bidir::Splat a{},b{};
        const bool lit=bidir::connectCamera(tracer,cam,rng,light,vertex,{},a);
        c[C_FEATURES]=0;
        const bool base=bidir::connectCamera(tracer,cam,rng,light,vertex,{},b);
        c[C_FEATURES]=AERIAL_PERSPECTIVE;
        assert(base && lit && luminance(b.rgb)>0.f);
        const SP expected=atmosphere::foreground(view,layers?50.f:500.f,w,false).through;
        const float ref=luminance(filmRgb(expected,w))/luminance(filmRgb(sp(1),w));
        const float ratio=luminance(a.rgb)/luminance(b.rgb);
        std::printf("films %d eye error %.7f splat %.7f expected %.7f\n",layers,err,ratio,ref);
        std::fflush(stdout);
        assert(err<1.e-6f && fabsf(ratio-ref)<.00001f);
    }
}
