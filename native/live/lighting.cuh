#pragma once
#include "photons.cuh"

// Straight shadow segment through glass, ice, water and thin films.
// Sun and sky (unbounded rays): Fresnel is evaluated with the refracted direction carried along
// the (straight) segment, so a parallel slab transmits (1-R1)(1-R2) instead of hitting false total
// internal reflection; Beer-Lambert uses the refracted path length; opaque frame texels count by
// coverage. A straight line is a light path only if every volume it enters is left through a
// parallel face (a slab does not turn a distant light, it only shifts it sideways). Other
// crossings require an explicit exit connection or a sampled BSDF path.
// Reference mode occludes every dielectric on straight shadow rays.
// Lamps (a connection to a point, limit < FAR_RAY): through a slab the light path between the two
// points is the refracted one, not this line. The line still tests what stands in between, and
// it measures the one parallel glass or ice slab it may cross: `entry` returns the slab's normal,
// `pane` its thickness (0: none) and `glass` its medium. Fresnel, absorption, direction and
// density of the refracted path are then the caller's (see the lamp job in walk()).
// For a lamp and receiver straddling a water surface, bend is the FIRST leg,
// from the analytical Snell connection. Trace it to the real water surface,
// then trace to the actual lamp. The two legs share the existing trace site.
// A missing expected crossing or a second volume rejects the connection.
// For a distant source, bend is the air-side direction of the submerged or
// embedded key. At the expected exit the connection continues along the
// air-side direction (Fresnel is already in E). `extra` is the contact gap cut off finite
// light connections; it still counts as optical path length.
SG V shadowRay(V o,V dir,float limit,float extra,Media medium,V bend,bool& crossed,unsigned& seed,
               V& entry,float& pane,unsigned& glass,int band=1) {
    crossed=false;
    const bool finite=limit<FAR_RAY;
    const V end=o+dir*limit;
    const bool strict=params.flags&REFERENCE;
    const bool turn=finite && dot3(bend,bend)>.5f;
    bool probing=!medium.current && !turn, entered=false;
    if(turn) dir=bend;
    V transmission=gray(1.f), optical=dir;
    entry=gray(0.f); pane=0.f; glass=0u;
    for(int i=probing?-1:0;i<64;++i) {
        // Probe and transmissive walk share this single optixTrace call site.
        Hit h=trace(o,dir,limit,probing?OPTIX_RAY_FLAG_TERMINATE_ON_FIRST_HIT:OPTIX_RAY_FLAG_NONE);
        if(probing) {
            // A miss of an unbounded ray (sun, sky) ends in the open haze layer, exactly as an escaping
            // camera/BSDF ray does; only finite connections use their remaining distance.
            if(h.t<0.f) return liveFog::shadow(0,o,dir,limit+extra,finite);
            unsigned m=materialOf(h);
            if(!transmissive(m) || (strict && dielectric(m))) return gray(0.f);
            probing=false;
            continue;
        }
        if(h.t<0.f) {
            if(entered || (turn && pane==0.f) || (!finite && dot3(bend,bend)>.5f)) return gray(0.f);
            return transmission*liveFog::shadow(medium.current,o,dir,limit+extra,finite);
        }
        const unsigned material=materialOf(h);
        if(!transmissive(material) || material==LIQUID_DROP || (strict && dielectric(material)))
            return gray(0.f);
        Surface s=unpack<SurfaceRead::Transmission>(h,o,dir);
        // Drops, wet panes and frosted interfaces have no straight slab
        // connection. Their light belongs to the sampled walks.
        if(sampledBoundary(s)) return gray(0.f);
        crossed=true;
        float path=entered?h.t*fabsf(dot3(dir,entry))/fmaxf(fabsf(dot3(optical,entry)),1e-3f):h.t;
        // Inside the slab of a lamp connection the caller absorbs along the refracted path.
        if(!(finite && entered)) transmission=transmission*liveFog::shadow(medium.current,o,dir,path,true);
        transmission=transmission*(1.f-s.coverage);
        if(thinFilm(s.material)) transmission=transmission*s.albedo*(1.f-filmInterface(optical,s.ng).fresnel);
        else {
            bool front=dot3(dir,s.ng)<0.f;
            Boundary b=boundary(medium,s.material,front,s.contact);
            V face=front?s.ng:-s.ng;
            bool entering=!medium.current && b.next.current, leaving=medium.current && !b.next.current;
            if(turn) {
                if(pane!=0.f || kind(s.material)!=3 || (!entering && !leaving) || fabsf(face.y)<(s.displaced?.7f:.98f))
                    return gray(0.f);
                const V rest=end-s.point;
                if(dot3(rest,face)>=0.f) return gray(0.f);
                dir=unit(rest); optical=dir;
                pane=-1.f;
            } else if(!finite && dot3(bend,bend)>.5f && !entered && solarExit::cover(s.contact,b,face)) {
                if(!solarExit::accepts(-face,dir,bend,b.from)) return gray(0.f);
                // Replace the proposal's air-water transmission by
                // air-cover-water. The angular Jacobian is unchanged.
                const float nw=indexOf(b.from,band), ng=indexOf(b.to,band);
                const Interface plate=solveInterface(-bend,-face,1.f,ng);
                const float direct=1.f-solveInterface(-bend,-face,1.f,nw).fresnel;
                const float inner=1.f-solveInterface(plate.refracted,-face,ng,nw).fresnel;
                if(!(direct>0.f)) return gray(0.f);
                transmission=transmission*((1.f-plate.fresnel)*inner/direct);
                dir=-plate.refracted; optical=dir; entered=true; entry=face;
            } else if(!finite && leaving && dot3(bend,bend)>.5f) {
                if(entered) {
                    if(fabsf(dot3(face,entry))<=.9999f) return gray(0.f);
                    entered=false;
                } else if(!solarExit::accepts(-face,dir,bend,b.from)) return gray(0.f);
                dir=bend; optical=bend; bend=gray(0.f); limit=FAR_RAY;
            } else if(finite) {
                if(entering && !entered && pane==0.f && kind(b.to)!=3) { entered=true; entry=face; }
                else if(leaving && entered && fabsf(dot3(face,entry))>.9999f) {
                    entered=false;
                    pane=h.t*fabsf(dot3(dir,entry)); glass=b.from;
                } else return gray(0.f);
            } else {
                if(entering && !entered) { entered=true; entry=face; }
                else if(leaving && entered && fabsf(dot3(face,entry))>.9999f) entered=false;
                else return gray(0.f);
                Interface f=interfaceAt(optical,s.ng,s.point,s.material,b,band,params.camera[C_TIME],params.waves,s.displaced);
                if(f.fresnel>=1.f) return gray(0.f);
                transmission=transmission*(1.f-f.fresnel);
                optical=f.refracted;
            }
            medium=b.next;
        }
        // Weak or long chains end by roulette with compensation, not by a hard cut-off.
        float strength=maximum(transmission);
        float survive=fminf(1.f,strength*1e3f)*(i>=12?.85f:1.f);
        if(survive<1.f) {
            if(random01(seed)>=survive) return gray(0.f);
            transmission=transmission*(1.f/survive);
        }
        o=finite?stepAlong(s.point,s.ng,dir):offsetPoint(s.point,s.ng,dir);
        limit=finite?dot3(end-o,dir):limit-h.t;
        if(limit<=0.f) return (entered || (turn && pane==0.f))?gray(0.f):transmission;
    }
    return gray(0.f);
}
// Deferred light estimate: contribution (crossed ? glassy : clear) * visibility, and its
// part carried by the first surface's diffuse lobe (crossed ? glassyD : clearD) * visibility.
// Connections to a lamp point also carry what is needed to move the estimate onto the refracted
// path if a slab turns out to lie in between: lamp, the density per unit area with which the point
// was drawn (0 for the sun and the sky), base, the estimate without its BSDF and MIS factors, and
// in bend the lamp's unit normal at the point. Negative lamp denotes a
// water connection whose first direction and contribution are known already.
// owned: a ReSTIR lamp sample (the strategy owns that light at the primary vertex: no MIS with BSDF sampling)
struct Shadow { V origin,dir,clear,glassy,clearD,glassyD,bend; float limit,extra,lamp; V base; bool owned; };
