// Prove that the reduced instruction streams validate and agree on
// representative inputs. Include zero masks at both edges of twilight,
// deep stacks, a curve inside discarded code and a second stage after it.
#include "../../native/graphics_fold.h"
#include <cstdio>
#include <random>
#include <stdexcept>
#include <vector>

namespace {
using namespace graphics;

void check(bool condition) {
    if(!condition) throw std::runtime_error("incorrect graphics reduction");
}

void append(Archive& a,Stage s,const std::vector<F4>& words,int payload=0) {
    if(a.words.empty()) a.words.push_back({MAGIC,VERSION,0,0});
    int n=int(words.size())-payload;
    a.words[0].z++;
    a.words[0].w+=n;
    a.words.push_back({float(s),float(n),0,0});
    a.words.insert(a.words.end(),words.begin(),words.end());
}

void compare(const Archive& a,const Archive& b,const float* camera,const Inputs& in) {
    auto u=a.bind(a.words.data(),camera),v=b.bind(b.words.data(),camera);
    check(u.mask==v.mask && a.inputs==b.inputs);
    for(int i=0;i<Stages;i++) if(u.mask&bit(i)) {
        V x=evaluate(u,Stage(i),in), y=evaluate(v,Stage(i),in);
        check(x.x==y.x && x.y==y.y && x.z==y.z);
    }
}

void daylightMasks() {
    Archive original;
    append(original,Sky,{{Value},{Time},{Sin},{Constant,1,1,1},{Add},
        {Constant,.04f,.04f,.04f},{Neg},{Constant,-.22f,-.22f,-.22f},
        {Sun},{Swizzle,1,1,1},{Smoothstep},{Mul},{Add}});
    append(original,Illuminant,{{Value},{Lambda},{Curve,380,80,6},{0,0,1,0},{1,2,0,0},
        {Source},{Swizzle,1,1,1},{Mul},{Rain},{Mix}},2);
    append(original,Sensor,{{Value},{Lambda},{Curve,400,100,4},{.1f,.22f,.13f,.04f},{Mul}},1);
    append(original,Wavelength,{{Lambda},{Curve,380,10,2},{1,0,0,0}},1);
    append(original,Post,{{Uv},{Tap},{Constant},{Mul}});
    append(original,RainFilm,{{Value},{Source},{Add}});
    append(original,graphics::Precipitation,{{Value},{Dir},{Position},{Dot},{Mul}});
    append(original,Streak,{{Value},{Source},{Mul}});
    append(original,Grain,{{Value},{MaterialTag},{Mul}});
    append(original,Snow,{{Value},{Source},{Max}});
    original.verify();
    // Like RainFilm, Snow runs after edits at eligible hits only.
    check(Snow==35 && (original.view.mask&TransportStages&bit(Snow)) && !(SurfaceStages&bit(Snow)));
    check((original.view.mask&(Mask(7)<<31))==(Mask(7)<<31));
    check((original.view.mask&PostReads) && !(ParticleStages&TransportStages));
    check(Grain==34 && (original.view.mask&SurfaceStages&TransportStages&bit(Grain)));
    float camera[128]{};
    camera[C_TIME]=11.5f;
    Inputs x{};
    x.value={.02f,.42f,2.f}; x.source={0,1,0};
    for(float day:{.9f,0.f,-.04f,std::nextafter(-.04f,-1.f),-.063f,-.22f,-.41f}) {
        for(float rain:{0.f,.5f,1.f}) {
            camera[15]=day;
            camera[C_RAIN]=rain;
            auto b=original;
            fold::frame(b,camera);
            check(b.words[b.view.offset[Sky]].y==(day>=-.04f?1:13));
            check(b.words[b.view.offset[Illuminant]].y==(rain==0.f?1:8));
            check(b.words[b.view.offset[Post]].y==4 && (b.view.mask&PostReads));
            check(b.words[b.view.offset[Wavelength]].y==2);
            for(int k=350;k<=850;k+=3) {
                x.wavelength=float(k);
                compare(original,b,camera,x);
            }
        }
    }
}

void crossing() {
    Archive a;
    append(a,Sky,{{Value}});
    append(a,Post,{{Value},
        {WaterPath},{Curve,0,1,4},{0,.25f,.5f,1},{Time},{Mul},
        {Constant,1,1,1},{Underwater},{Sub},{Mul},{Add},
        {Uv},{Tap},{Moonlight},{Mul},{Rain},{Mul},{Underwater},{Mul},{Add}},1);
    append(a,Wavelength,{{Value}});
    a.verify();
    auto table=a.words;
    table.push_back({7,8,9,10});
    std::vector<F4> words;
    auto variants=fold::livePost(a,table,words);
    check(words.size()>table.size() && !std::memcmp(words.data(),table.data(),sizeof(F4)*table.size()));
    float camera[128]{};
    camera[5]=camera[6]=camera[10]=camera[12]=camera[13]=1.f;
    auto read=[](int x,int y) { return vec(.03f*x,.4f,.08f*y); };
    float water[32];
    for(int i=0;i<32;++i) water[i]=.17f*i-1.f;
    for(int i=0;i<32;++i) {
        const bool wet=(i&1)!=0;
        camera[C_UNDERWATER]=wet?1.f:0.f;
        camera[C_TIME]=float(i)*.73f;
        camera[C_RAIN]=float(i%5)*.17f;
        camera[C_MOON]=float(i%6)*.112f;
        const auto before=a.bind(a.words.data(),camera);
        auto after=a.bind(words.data(),camera);
        variants.select(after,wet);
        check(after.offset[Post]>=table.size());
        check(bool(after.mask&PostReads)==wet && bool(after.mask&PostWater)!=wet);
        check(after.offset[Wavelength]==before.offset[Wavelength] && after.offset[Sky]==before.offset[Sky]);
        for(int y=0;y<4;++y) for(int x=0;x<8;++x) {
            const auto p=grade(before,postView(camera),read(x,y),x,y,8,4,read,true,water);
            const auto q=grade(after,postView(camera),read(x,y),x,y,8,4,read,true,wet?nullptr:water);
            check(p.x==q.x && p.y==q.y && p.z==q.z);
        }
    }
}

void trees() {
    std::mt19937 rng(1337);
    auto number=[&]() {
        static const float values[]={0,0,1,-1,-.22f,.04f,1.e-38f,1.e-6f,1.e7f};
        return values[rng()%std::size(values)];
    };
    const Op unary[]={Neg,Swizzle,Saturate,Cos,Abs,Normalize,Floor,Fract,Sqrt,Blackbody};
    const Op binary[]={Add,Mul,Div,Sub,Pow,Mul,Step,Max};
    const Op ternary[]={Vec3,Mix,Clamp,Mix,Smoothstep};
    int reduced=0;
    for(int run=0;run<4000;run++) {
        std::vector<F4> words;
        int depth=0;
        for(int i=0;i<63;i++) {
            int n=depth==STACK?2:std::min(depth,int(rng()%4));
            if(n==0) {
                const Op leaves[]={Constant,Sun,Rain,Value,Source,Time,Constant,Lambda};
                float x=number();
                words.push_back({float(leaves[rng()%std::size(leaves)]),x,x,x});
            } else {
                const Op op=n==1?unary[rng()%std::size(unary)]:n==2?binary[rng()%std::size(binary)]:ternary[rng()%std::size(ternary)];
                words.push_back({float(op),0,0,0});
            }
            depth+=1-n;
        }
        while(--depth) words.push_back({Mul,0,0,0});
        Archive a;
        append(a,Illuminant,words);
        a.verify();
        auto b=a;
        float camera[128]{};
        camera[14]=number(); camera[15]=number(); camera[C_RAIN]=number();
        fold::frame(b,camera);
        check(b.words.size()<=a.words.size());
        reduced+=b.words.size()<a.words.size();
        for(int k=0;k<8;k++) {
            Inputs x{};
            x.value={number(),number(),number()};
            x.wavelength=390.f+float(rng()%420);
            x.source={1,0,0};
            compare(a,b,camera,x);
        }
    }
    check(reduced>500);
    std::printf("reduced %d / 4000 trees\n",reduced);
}
} // namespace
int main() {
    daylightMasks();
    crossing();
    trees();
    std::puts("PASS graphics masks, curve payloads and nested expressions");
}
