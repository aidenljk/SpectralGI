#pragma once
#include "ordinates.cuh"

// The sun coordinate was integrated out when the view was built. A
// camera ray needs the remaining altitude, zenith and azimuth coordinates.
// This header is also exercised by the independent CPU transport tests.
namespace atmosphere {
struct Slice {
    const F4* records;
    int groups,heights,rings,columns;
};

SG Slice localField(const F4* table,bool detailed) {
    const Grid g=resolution(detailed);
    const int groups=detailed?PHOTO_GROUPS:LIVE_GROUPS;
    return {table+localOffset(g.width,g.height,groups),groups,g.heights,g.zeniths,g.azimuths};
}

struct Location {
    Interval h,v,a;
};
SG Location locate(const Slice& l,float height,float mu,float solar,float dot) {
    Grid g{};
    g.zeniths=l.rings;
    const float r=horizontal(solar)*horizontal(mu);
    const float c=(dot-mu*solar)/fmaxf(1.e-7f,r);
    return {axis(sqrtf(height*(1.f/TOP))*(l.heights-1),l.heights),
            zenithAxis(g,height,mu),
            axis(acosf(clampf(c,-1.f,1.f))*(l.columns/PI)-.5f,l.columns)};
}
SG F4 fieldSample(const F4* p,const Slice& l,const Location& t,int stride) {
    const int row=l.columns*stride;
    const int next=l.rings*row;
    const F4* a=p+t.h.a*next+t.v.a*row+t.a.a*stride;
    const F4* b=a+next;
    F4 low=combine(combine(a[0],a[stride],t.a.f),combine(a[row],a[row+stride],t.a.f),t.v.f);
    F4 high=combine(combine(b[0],b[stride],t.a.f),combine(b[row],b[row+stride],t.a.f),t.v.f);
    return combine(low,high,t.h.f);
}

// Camera-to-hit distances are short relative to a scale height. Keep
// extinction coloured and integrate a height-varying column. The source
// is evaluated at the midpoint of each interval.
struct Cell {
    float length,height,vertical,solar,cosine;
    V mass;
};
SG Cell atmosphereCell(float h,float v,float s,float dot,float a,float b) {
    const float m=.5f*(a+b),r=PLANET+h;
    const float z=clampf(altitude(h,v,m),0.f,TOP);
    const V low=atmosphereDensity(clampf(altitude(h,v,a),0.f,TOP));
    const V high=atmosphereDensity(clampf(altitude(h,v,b),0.f,TOP));
    const V mass=(low+atmosphereDensity(z)*4.f+high)*((b-a)/6.f);
    return {b-a,z,clampf((r*v+m)/(PLANET+z),-1.f,1.f),clampf((r*s+m*dot)/(PLANET+z),-1.f,1.f),dot,mass};
}
SG V beamRgb(const F4* records,Interval h,float cosine,float direct) {
    const F4* a=records+2*h.a;
    const V r=mix3(color3(a[0]),color3(a[2]),h.f);
    const V m=mix3(color3(a[1]),color3(a[3]),h.f);
    return (r*rayleighPhase(cosine)+m*phase(.75f,cosine))*direct;
}
SG V localRgb(const Slice& l,const Cell& p,float direct,float moon=0.f) {
    const Location t=locate(l,p.height,p.vertical,p.solar,p.cosine);
    const F4* field=l.records+2*l.heights;
    V source=color3(fieldSample(field,l,t,1));
    if(direct>0.f) source=source+beamRgb(l.records,t.h,p.cosine,direct);
    if(moon>0.f) {
        const F4* lunar=field+l.heights*l.rings*l.columns*(1+l.groups);
        source=source+beamRgb(lunar,t.h,-p.cosine,moon);
    }
    return source*p.length;
}

SG V monochromaticGas(const F4* data,float nm,float turbidity) {
    const float u=clampf(nm-360.f,0.f,470.f);
    const int i=min(int(u),ONE_NM-2);
    V e=mix3(color3(data[EXTINCTION+i]),color3(data[EXTINCTION+i+1]),u-i);
    e.y*=aerosol550(turbidity);
    return e;
}

SG float reconstructed(const F4* table,F4 x,F4 y,Basis b,int groups,float nm) {
    const int j=b.first%3;
    const F4 q=b.weight;
    const float value=j==0?x.x*q.x+x.y*q.y+x.z*q.z+y.x*q.w:
                      j==1?x.y*q.x+x.z*q.y+y.x*q.z+y.y*q.w:
                           x.z*q.x+y.x*q.y+y.y*q.z+y.z*q.w;
    const float column=mix1(x.w,y.w,momentBlend(nm,groups,b.first/3));
    return fmaxf(0.f,value-column*residual(table,nm));
}

SG float multipleAt(const F4* table,const Slice& l,const Location& t,float nm) {
    const Basis b=basis(nm,l.groups*3);
    const F4* data=l.records+l.heights*(2+l.rings*l.columns)+b.first/3;
    const F4 x=fieldSample(data,l,t,l.groups),y=fieldSample(data+1,l,t,l.groups);
    return reconstructed(table,x,y,b,l.groups,nm);
}

struct ScatterFactors { V solarColumn; float molecular,aerosol; };
SG ScatterFactors collimated(const F4* table,const Cell& p,float visibility) {
    if(visibility<=0.f || p.solar<horizonCos(p.height)) return {};
    return {solarColumns(table,p.height,p.solar),visibility*rayleighPhase(p.cosine),
            visibility*phase(.75f,p.cosine)};
}

SG float monochromaticLight(const Cell& p,V gas,const ScatterFactors& beam,float diffuse) {
    const float r=gas.x*p.mass.x,m=.908f*gas.y*p.mass.y;
    const float key=expf(-dot3(gas,beam.solarColumn));
    return (r*beam.molecular+m*beam.aerosol)*key+(r+m)*diffuse;
}
} // namespace atmosphere
