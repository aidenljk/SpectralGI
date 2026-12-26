#include "../../native/diffusion_graph.h"
#include "../../native/slab.cuh"
#include <cstdio>
#include <cstdlib>
using namespace diffusion;
static void verify(bool ok,const char* what) {if (!ok) {std::fprintf(stderr,"FAIL %s\n",what);std::exit(1);}}
static Face make(int normal,unsigned index,V low,float w,float h,unsigned profile=Snow) {
    Quad q{};
    q.material=MATERIAL|(profile<<8);
    for (int j=0;j<4;j++) {
        int i=(normal&1)?j:((4-j)&3);
        V p=low+basis(normal/2,(i==1||i==2)?w:0.f,(i==2||i==3)?h:0.f,0.f);
        q.v[j].x=p.x; q.v[j].y=p.y; q.v[j].z=p.z;
    }
    Face f{};
    verify(describe(q,index,f) && int(f.normal)==normal,"quad orientation");
    return f;
}
static float norm(V a) {return sqrtf(dot3(a,a));}
// Exponential of the 2x2 transport matrix with black rear boundary.
// Keep the unnormalised quantities separate from the GPU partition.
static double solution(double gamma,double s,double d,double* transmission=nullptr) {
    const double u=std::sinh(gamma*d)/gamma;
    const double t=1./(std::cosh(gamma*d)+std::hypot(gamma,s)*u);
    const double r=s*u*t;
    if(transmission) *transmission=t;
    return t/(t+r);
}
static void slabCheck(Graph& box) {
    auto view=box.view();
    double err=0,t;
    const double fraction=solution(5.,144.,.19,&t);
    verify(std::abs(t-.03)<.001,"blue transmission in a 19 cm snowpack");
    verify(std::abs(transmittedFraction(coefficients(Snow,470),.19f)-fraction)<1.e-6,"snow streams");
    for(unsigned id:{Packed,Ice}) {
        const double g=id==Packed?1.040:.922,k=id==Packed?.0163:.0145;
        const double s=g*g/(4*k)-k;
        auto c=coefficients(id,450);
        verify(std::abs(c.attenuation-g)<1.e-6 && std::abs(c.scattering-s)<2.e-6,"Cooper layer fit");
    }
    for(int i=0;i<6;i++) {
        const Face& a=box.faces[i];
        const Face& b=box.faces[i^1];
        verify(a.opposite==unsigned((i^1)+1),"opposite surfaces");
        const int axis=i/2;
        const float depth=std::abs(a.low[axis]-b.low[axis]);
        const V n=normal(a);
        V pos=read3(a.low)+basis(axis,.03f,.05f,0.f);
        V wo=unit(n+vec(.17f,-.26f,.32f));
        End same{unsigned(i+1),pos,wo,{}},other=same;
        float g=1.f,h=1.f;
        const auto x=splitSlab(view,i+1,same,.1f,.99f,g);
        const auto y=splitSlab(view,i+1,other,.1f,0.f,h);
        verify(!x.through && y.through && y.depth==depth && other.face==a.opposite,"slab branch");
        verify(norm(other.p-pos+n*depth)<2.e-5f,"exit position");
        float gain=1.f;
        auto back=other;
        const auto z=splitSlab(view,a.opposite,back,.1f,0.f,gain);
        verify(z.through && gain==h && back.face==unsigned(i+1),"reverse probability");
        verify(norm(back.p-pos)<1.e-6f && norm(back.wo-wo)<2.e-7f,"reverse orientation");
        gain=1.f;
        const auto edge=splitSlab(view,i+1,other,.1f,0.f,gain);
        verify(!edge.profile && gain==1.f && other.face==a.opposite,"unchanged edge path");
        verify(std::abs(1./g+1./h-1)<1.e-7,"branch measure");
        for(int nm=360;nm<=830;nm++) {
            const float r=diffusion::fraction(x,float(nm),.75f),u=diffusion::fraction(y,float(nm),.75f);
            verify(r>=0 && u>=0 && std::abs(double(r)+u-1.)<1.e-7,"white furnace");
        }
    }
    for(unsigned id:{Snow,Powder,Packed,Ice}) for(int j=720;j<=1660;++j) {
        const auto c=coefficients(id,.5f*j);
        double prev=1.;
        for(int mm=1;mm<=16;mm++) {
            const float d=mm/16.f;
            const double q=transmittedFraction(c,d);
            verify(q>0. && q<prev,"attenuation with depth");
            prev=q;
            err=std::max(err,std::abs(q-solution(c.attenuation,c.scattering,d)));
        }
    }
    std::printf("snow T(470 nm, 19 cm) %.7f max two-flux error %.9g\n",t,err);
    verify(err<4.e-7,"slab reference");
    auto open=box;
    open.faces.pop_back();
    open.build();
    for(const auto& a:open.faces) verify(!a.opposite,"open box");
    auto overlap=box;
    overlap.add(make(1,7,vec(1,0,0),.125f,.375f),4,-12,80,-9);
    overlap.build();
    for(const auto& a:overlap.faces) verify(!a.opposite,"non-manifold box");
    auto gap=box;
    gap.faces[0].low[0]-=.5f;
    gap.build();
    for(const auto& a:gap.faces) verify(!a.opposite,"air gap");
}
// A plate of unit tiles with a through hole. The material chart spans
// multiple section instances. Cap tiles in the interior have no direct
// connection to a side wall.
static Graph tiled(int axis,bool hole) {
    const int u=(axis+1)%3,v=(axis+2)%3;
    auto present=[&](int x,int y) {
        return x>=0 && y>=0 && x<7 && y<6 && (!hole || x!=2 || y!=4);
    };
    Graph g;
    float extent[3]={1,1,1};
    extent[axis]=.25f;
    for(int x=0;x<7;x++) for(int y=0;y<6;y++) if(present(x,y)) {
        const unsigned section=1+unsigned(x>=4)+2*unsigned(y>=3);
        for(int n=0;n<6;n++) {
            const int k=n/2,sign=n&1?1:-1;
            if(k==u && present(x+sign,y)) continue;
            if(k==v && present(x,y+sign)) continue;
            const auto origin=basis(axis,float(x),float(y),0.f)+basis(k,0.f,0.f,n&1?extent[k]:0.f);
            g.add(make(n,unsigned(g.faces.size()),origin,extent[(k+1)%3],extent[(k+2)%3],Ice),
                  section,-6,2,-5);
        }
    }
    return g;
}

static void tiledCheck() {
    unsigned seed=179971;
    int crossed=0,samples=0;
    float worst=0;
    for(int axis=0;axis<3;axis++) for(bool hole:{false,true}) {
        Graph g=tiled(axis,hole);
        std::reverse(g.faces.begin(),g.faces.end());
        g.build();
        int paired=0;
        for(const auto& f:g.faces) {
            verify(bool(f.opposite)==(f.normal/2==unsigned(axis)),"tiled slab coverage");
            verify(f.radiusRow==ice_grid::row(false,.25f),"ice profile shared with side walls");
            if(f.opposite) ++paired;
        }
        verify(paired==(hole?82:84),"tiled slab count");
        auto a=g.view();
        for(unsigned i=0;i<g.faces.size();i++) {
            const auto& f=g.faces[i];
            if(!f.opposite) continue;
            const V wo=unit(normal(f)+vec(.13f,.27f,-.18f));
            for(int j=0;j<512;j++) {
                const float x=random01(seed),y=random01(seed);
                V p=read3(f.low)+basis(axis,x,y,0.f);
                const float t=random01(seed)*2*PI;
                const float r=random01(seed);
                auto end=walk(a,i+1,p,wo,cosf(t),sinf(t),r);
                const unsigned tile=end.face;
                float gain=1.f;
                const auto s=splitSlab(a,i+1,end,.3f,0.f,gain);
                verify(s.radiusRow==f.radiusRow,"reverse lateral profile");
                if(!s.profile) {
                    verify(g.faces[tile-1].normal!=f.normal,"unmatched tile on incident plane");
                    continue;
                }
                verify(s.through && s.depth==.25f && g.faces[tile-1].opposite==end.face,"tile reflection");
                ++samples;
                if(tile!=i+1) ++crossed;
                const V d=-end.tangent;
                auto back=walk(a,end.face,end.p,end.wo,component(d,(axis+1)%3),component(d,(axis+2)%3),r);
                float inv=1.f;
                const auto reverse=splitSlab(a,end.face,back,.3f,0.f,inv);
                verify(reverse.through && back.face==i+1 && gain==inv,"reversible tiled exit");
                const float error=norm(back.p-p);
                worst=std::max(worst,error);
                verify(error<2.e-5f && norm(back.wo-wo)<1.e-6f,"tiled reciprocal path");
            }
        }
        // Removing a single interior tile, even one far from the
        // starting face, invalidates the whole pair.
        auto open=g;
        open.faces.erase(open.faces.begin()+open.faces.size()/2);
        open.build();
        for(auto& f:open.faces) verify(!f.opposite && !f.radiusRow,"missing tile");
        auto different=g;
        different.faces[3].profile=Wax;
        different.build();
        for(auto& f:different.faces) verify(!f.opposite && !f.radiusRow,"mixed materials");
        auto extra=g;
        extra.faces.push_back(g.faces[0]);
        extra.build();
        for(auto& f:extra.faces) verify(!f.opposite && !f.radiusRow,"ambiguous tile");
    }
    verify(crossed>50000,"insufficient crossings");
    std::printf("tiled %d, changed tile %d, reverse error %.9g\n",samples,crossed,worst);
}
// Reassigning instance IDs changes the GPU lookup without changing the
// chart. Compare each update against a fresh build including slab pairing.
static void checkUpdates(const Graph& previous) {
    auto check=[&](Graph next,bool reusable) {
        auto ref=next;
        ref.build();
        for(auto& f:next.faces) {
            std::fill(f.neighbour,f.neighbour+4,0xffffffffu);
            f.opposite=0xffffffffu;
            f.radiusRow=1234.f;
        }
        verify(next.canReuse(previous)==reusable,"chart reuse decision");
        next.build(&previous);
        verify(next.links==ref.links && next.slots==ref.slots,"updated chart slots");
        for(unsigned i=0;i<ref.faces.size();++i) {
            const auto& a=ref.faces[i]; const auto& b=next.faces[i];
            verify(std::equal(a.neighbour,a.neighbour+4,b.neighbour) && a.opposite==b.opposite && a.radiusRow==b.radiusRow,
                   "updated edge or slab pairing");
            verify(find(next.view(),b.instance,b.quad)==i+1,"remapped face");
        }
    };
    Graph moved=previous;
    for(auto& f:moved.faces) { f.instance+=52; f.quad+=305; }
    check(moved,true);
    for(auto& f:moved.faces) { f.low[0]+=4096; f.low[2]-=256; }
    check(moved,true);
    auto changed=moved;
    changed.faces.back().low[0]+=.0625f;
    check(changed,false);
    changed=moved;
    changed.faces.back().size[0]*=.5f;
    check(changed,false);
    changed=moved;
    changed.faces.back().profile=Wax;
    check(changed,false);
    changed=moved;
    changed.faces.back().normal^=1;
    check(changed,false);
    changed=moved;
    changed.faces.pop_back();
    check(changed,false);

    // Half-away rounding is not invariant to translation through zero.
    Graph before;
    before.add(make(5,1,gray(0),1,1),0,-1.f-1.f/512,0,0);
    before.add(make(5,2,gray(0),1,1),0,-1.f/512,0,0);
    before.build();
    auto after=before;
    for(auto& f:after.faces) f.low[0]+=1.f/256;
    verify(before.links==1 && !after.canReuse(before),"half-grid rebase");
    after.build(&before);
    verify(after.links==0,"edge across a rounding boundary");
    for(int i=-65536;i<=65536;++i) {
        Face q{};
        q.low[0]=i/512.f;
        q.low[1]=std::nextafter(q.low[0],-1.e10f);
        q.low[2]=std::nextafter(q.low[0],1.e10f);
        const EdgeGrid grid(q);
        for(unsigned j=0;j<3;j++)
            verify(grid.low[j]==std::llround(double(q.low[j])*256.),"grid rounding");
    }
}

int main() {
    tiledCheck();
    unsigned seed=199;
    // Closed box including two thin faces and four quarter-turn creases.
    Graph g;
    const V dims=vec(1,.125f,.375f);
    for (int n=0;n<6;++n) {
        int a=n/2;
        auto base=basis(a,0.f,0.f,(n&1)?component(dims,a):0.f);
        g.add(make(n,n,base,component(dims,(a+1)%3),component(dims,(a+2)%3)),3,-12,80,-9);
    }
    g.build(); verify(g.links==12,"box adjacency");
    checkUpdates(g);
    slabCheck(g);
    auto view=g.view();
    double peak=0,dir=0;
    unsigned hops=0;
    for(int i=0;i<180000;++i) {
        int initial=i%6;
        unsigned id=find(view,3,initial);
        verify(id==unsigned(initial+1) && !find(view,2,initial),"lookup");
        const Face& f=g.faces[id-1];
        float angle=random01(seed)*2*PI, du=cosf(angle),dv=sinf(angle);
        V x=read3(f.low)+basis(initial/2,random01(seed)*f.size[0],random01(seed)*f.size[1],0.f);
        V wo=unit(normal(f)+vec(.3f,-.45f,.72f));
        float r=SUPPORT*random01(seed);
        auto to=walk(view,id,x,wo,du,dv,r);
        const Face& j=g.faces[to.face-1];
        if(id!=to.face)++hops;
        const int a=j.normal/2;
        auto back=walk(view,to.face,to.p,to.wo,-component(to.tangent,(a+1)%3),-component(to.tangent,(a+2)%3),r);
        const float dist=norm(back.p-x),error=norm(back.wo-wo);
        if(dist>peak)peak=dist;
        // At exactly a corner the chart is multi-valued. Away from a seam the frame must return too.
        if(back.face==id && error>dir)dir=error;
        verify(dist<.00005f && (back.face!=id || error<1.e-6f),"reversible geodesic");
        verify(std::abs(dot3(wo,normal(f))-dot3(to.wo,normal(j)))<1.e-6f,"solid angle");
    }
    verify(hops>75000,"folded edge coverage");
    std::printf("crossings %u positional max %.9g direction max %.9g\n",hops,peak,dir);
    Graph flat;
    flat.add(make(5,99,gray(0),1,1),1,0,0,0);
    flat.add(make(5,42,gray(0),1,1),2,1,0,0);
    flat.build();
    verify(flat.links==1,"two coplanar neighbouring sections");
    auto point=walk(flat.view(),1,vec(.95f,.4f,0),vec(0,0,1),1,0,.27f);
    verify(point.face==2 && std::abs(point.p.x-1.22f)<1.e-6,"coplanar travel");
    flat.faces[1].profile=Wax;
    flat.build();verify(flat.links==0,"different medium");
    point=walk(flat.view(),1,vec(.95f,.4f,0),vec(0,0,1),1,0,.27f);
    verify(point.face==1 && std::abs(point.p.x-.78f)<1.e-6,"mirror boundary");
    flat.faces[1].profile=Snow;
    flat.add(make(0,7,gray(0),1,1),2,1,0,0);
    flat.build();verify(flat.links==0,"non-manifold edge");
    // Same two endpoints as MaterialMapTest. The high byte can resemble
    // a pigment ID or have its sign bit set on the Java side.
    constexpr unsigned wide=0x4fe71fu, warm=0xf1c7feu;
    verify(Encoded{wide}.active() && Encoded{warm}.active(),"custom word");
    verify(!Encoded{0x0fe71du}.active() && !Encoded{0x4fc01fu}.active(),"local or malformed profile");
    const Model custom=model(wide);
    verify(norm(custom.scale-vec(1.f/512,.03125f,.25f))<1.e-7f &&
           std::abs(custom.strength-20.f/31)<1.e-7f,"custom profile decode");
    verify(model(warm).strength==1.f && model(warm).scale.x==.25f,"signed profile");
    verify(model(0x4f0001u).strength==model(Snow).strength,"legacy pigment");
    Graph tinted;
    tinted.add(make(5,1,gray(0),1,1,wide),1,0,0,0);
    tinted.add(make(5,2,gray(0),1,1,wide),2,1,0,0);
    tinted.build();
    verify(tinted.links==1,"matching custom profile");
    for(unsigned bit : {0u,1u,7u,12u,16u,22u}) {
        tinted.faces[1].profile=wide^(1u<<bit);
        tinted.build();
        verify(tinted.links==0,"custom profile seam");
    }
    double err=0,mc=0;
    for (unsigned id : {unsigned(Snow),unsigned(Powder),unsigned(Packed),unsigned(Ice),
                        unsigned(Wax),unsigned(Mineral),unsigned(Authored),wide,warm,0xf9e79eu}) {
        Model m=model(id);
        for(int l=360;l<=830;l+=47) {
            float d=wavelengthScale(m.scale,float(l));
            const int n=40960;
            double integral=0,expected=0,sampled=0;
            for(int j=0;j<n;j++) {
                const float u=(j+.5f)/n, r=radius(u,m.scale);
                integral+=radial(u*SUPPORT,d)*SUPPORT/n;
                expected+=u*SUPPORT*radial(u*SUPPORT,d)*SUPPORT/n;
                sampled+=r*radial(r,d)/mixture(r,m.scale)/n;
            }
            err=std::max(err,std::abs(integral-1));
            mc=std::max(mc,std::abs(expected-sampled));
        }
    }
    std::printf("profile integral error %.9g first-moment error %.9g\n",err,mc);
    verify(err<2.e-5 && mc<.0001,"spectral normalization");
    std::puts("PASS reversible subsurface diffusion");
}
