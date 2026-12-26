#include "../../native/graphics_fold.h"
#include <cstdio>
#include <random>
#include <stdexcept>
#include <vector>

// Exercise the maximum verified depth and all arities. Compare the post
// register stack and the transport evaluator on identical verified words.
namespace {
struct Read {
    V operator()(int x,int y) const { return vec(1.f-x*.25f,.13f*y,(x+y)*.23f); }
};
}
int main() {
    using namespace graphics;
    std::mt19937 rng(303471);
    float camera[512]{};
    int deepest=0;
    for(int i=0;i<2048;++i) {
        Archive a;
        a.words={{MAGIC,VERSION,1,0},{Post,0,0,0}};
        int sp=0;
        const auto scalar=[&]() {return int(rng()%100-50)*.05f;};
        for(int j=0;j<60 || sp>1;++j) {
            int n=j>=60?2:!sp || (i%8==0 && j<STACK)?0:sp==STACK?2:int(rng()%4);
            if(n>sp) n=0;
            const Op leaves[]{Value,WaterPath,ViewRay,Texel,Uv,Moonlight,Underwater,Constant};
            const Op unary[]{Neg,Tap,Abs,Saturate,Sqrt,Luma,Exp,Log};
            const Op binary[]{Add,Sub,Mul,Div,Dot,Max,Min,Cross};
            const Op ternary[]{Smoothstep,Mix,Vec3,Clamp};
            const Op op=n==0?leaves[rng()%8]:n==1?unary[rng()%8]:n==2?binary[rng()%8]:ternary[rng()%4];
            sp+=1-n;
            deepest=std::max(deepest,sp);
            F4 w{float(op),0,0,0};
            if(op==Constant) w={float(op),scalar(),scalar(),scalar()};
            a.words.push_back(w);
        }
        a.words[0].w=a.words[1].y=float(a.words.size()-2);
        a.verify();
        const auto v=a.bind(a.words.data(),camera);
        for(int k=0;k<16;++k) {
            Inputs in{};
            in.value=vec(scalar(),scalar(),scalar());
            in.dir=vec(scalar(),scalar(),scalar());
            in.uv=vec(.11f*k,.07f*k,0);
            in.source=vec(float(k&1),.37f,k?3.1f:-1.f);
            const Image<Read> pixels{4,3,{}};
            const V x=run(v,Post,in,pixels),y=run<true>(v,Post,in,pixels);
            if(x.x!=y.x || x.y!=y.y || x.z!=y.z) throw std::runtime_error("post stack mismatch");
        }
    }
    if(deepest!=STACK) throw std::runtime_error("missing full stack");
    std::printf("32768 exact post evaluations, max depth %d\n",deepest);
}