#pragma once
#include "star_spectrum.cuh"
// Transport-side reconstruction from the atmospheric solution. A material
// or sensor extension sees the actual path wavelength, including the sun's
// spectral lines. RGB-authored sky and key replacements retain their own SPD.
namespace atmosphere {
SG_OPTICAL SP directSpectrum(V rgb,const Wavelengths w) {
    const F4* data=params.sky.columns;
    const bool moon=sun().y<=0.f;
    if(graphics::active(params.shaders,graphics::Key) || (moon && !params.sky.moon.values))
        return unboundedSpectrum(OFF.rgbTable,rgb,w);
    // Geometric compression under water, the disk solid angle, daylight
    // and cloud visibility multiply every wavelength by the same scalar.
    const float peak=maximum(color3(data[moon?MOON:KEY]));
    const float gain=peak>0.f?maximum(rgb)/peak:0.f;
    SP out;
    for(int i=0;i<NW;++i)
        out.v[i]=gain*extraterrestrial(data,w.l[i])*directTransfer(data,w.l[i],moon);
    return out;
}
SG F4 skyMix(F4 a,F4 b,float m) {
    return four(mix3(color3(a),color3(b),m),mix1(a.w,b.w,m));
}
SG F4 groupAt(const F4* p,SkyPoint a,int groups) {
    const F4* q=p+groups*a.width;
    return skyMix(skyMix(p[0],p[groups],a.u),skyMix(q[0],q[groups],a.u),a.v);
}
SG float skyTransfer(SkyPoint a,float nm) {
    const bool detailed=params.sky.detailed;
    const int groups=detailed?PHOTO_GROUPS:LIVE_GROUPS;
    const int pixels=detailed?PHOTO_W*PHOTO_H:LIVE_W*LIVE_H;
    const Basis b=basis(nm,3*groups);
    // Four adjacent knots occupy just two triples, even at the endpoints.
    const int lower=pixels*(1+groups);
    const int plane=a.width*(1+(detailed?PHOTO_H:LIVE_H)/2);
    const int at=a.index>=lower ? lower+3*plane+(a.index-lower)*groups : pixels+a.index*groups;
    const F4* p=params.sky.columns+VIEW+at+b.first/3;
    const F4 x=groupAt(p,a,groups),y=groupAt(p+1,a,groups);
    return reconstructed(params.sky.columns,x,y,b,groups,nm);
}

SG float diffuseTransfer(const F4* data,int groups,float nm) {
    const Basis b=basis(nm,3*groups);
    const F4* q=data+IRRADIANCE+b.first/3;
    return reconstructed(data,q[0],q[1],b,groups,nm);
}
// The extra pair of planes contains the radiance from a white boundary
// through the whole air column. Direct light is shadowed independently.
// Apply the ground reflectance before integrating over the observer.
SG_OPTICAL SP boundaryTransfer(SkyPoint a,V ground,float lit,const Wavelengths w) {
    const bool detailed=params.sky.detailed;
    const int groups=detailed?PHOTO_GROUPS:LIVE_GROUPS;
    const int height=detailed?PHOTO_H:LIVE_H;
    const int n=a.width*(1+height/2);
    const int index=a.index-a.width*height*(1+groups);
    const auto* data=params.sky.columns;
    const auto* first=data+storage(detailed)+index*groups;
    SP out=albedoSpectrum(OFF.rgbTable,ground,w);
    for(int i=0;i<NW;++i) {
        const float nm=w.l[i];
        const Basis b=basis(nm,3*groups);
        const F4* x=first+b.first/3;
        const F4* y=x+n*groups;
        const float direct=reconstructed(data,groupAt(x,a,groups),groupAt(x+1,a,groups),b,groups,nm);
        const float diffuse=reconstructed(data,groupAt(y,a,groups),groupAt(y+1,a,groups),b,groups,nm);
        out.v[i]*=direct*lit+diffuse;
    }
    return out;
}
// The direct beam crosses a different column on its way to the
// deck than on its way to the camera. Diffuse irradiance includes all
// computed orders. Both are transfer factors per unit solar irradiance.
SG_OPTICAL SP cloudSpectrum(CloudFactors light,const Wavelengths w,V d) {
    const auto& sky=params.sky;
    const auto* data=sky.columns;
    const int groups=sky.detailed?PHOTO_GROUPS:LIVE_GROUPS;
    cloudDrops::Angle angle{};
    if(light.single>0.f) angle=cloudDrops::angle(d,color3(sky.drops.projected[cloudDrops::angles]),sky.drops.ice);
    SP out;
    for(int i=0;i<NW;++i) {
        const float nm=w.l[i],u=clampf(nm-360.f,0.f,float(ONE_NM-1));
        const int k=min(int(u),ONE_NM-2);
        const F4* p=data+BEAM+k;
        const float beam=mix1(p[0].z,p[1].z,u-k);
        const float diffuse=diffuseTransfer(data,groups,nm);
        float direct=light.beam;
        if(light.single>0.f) direct+=light.single*cloudDrops::phase(*sky.drops.table,angle,nm,sky.drops.ice);
        out.v[i]=extraterrestrial(data,nm)*(direct*beam+light.sky*diffuse);
    }
    return out;
}
SG_OPTICAL SP domeSpectrum(V rgb,const Wavelengths w,V dir) {
    const auto& sky=params.sky;
    const V s=sun();
    const bool air=s.y>-.153f || moonlit();
    if(graphics::active(params.shaders,graphics::Sky) || (!air && !sky.rain.table && !sky.daylight.weights))
        return unboundedSpectrum(OFF.rgbTable,rgb,w);
    // Clouds and unresolved drops are additive terms in the baked map.
    // Separate the clear-sky and rain contributions before RGB upsampling.
    SP result=sp(0.f);
    const auto uv=skyUV(sky,dir);
    if (sky.rain.table) {
        const float amount=latLongWeight(uv,sky.map);
        if(amount>0.f) {
            const auto a=rainbow::angle(acosf(clampf(-dot3(dir,s),-1.f,1.f))*(180.f/PI));
            const V key=domeKey();
            rgb=rgb-key*rainbow::rgb(sky.rain,a)*amount;
            result=directSpectrum(key,w);
            for(int i=0;i<NW;++i)
                result.v[i]*=rainbow::phase(sky.rain,a,w.l[i])*amount;
        }
    }
    if(sky.daylight.weights) {
        const CloudLight light=cloudLookup(sky.daylight,uv);
        const float single=sky.drops.amplitude?cloudDrops::strength(sky.drops,uv):0.f;
        if(light.beam>0.f || light.sky>0.f || single>0.f) {
            rgb=rgb-(color3(sky.columns[DECK])*light.beam+nonnegative(diffuseSky())*light.sky);
            result=result+cloudSpectrum({light.beam,light.sky,single},w,dir);
        }
    }
    if (air) {
        float trans=1.f;
        if (const float* f=sky.airTransmission)
            trans=latLongScalar(uv,f[uv.a],f[uv.b],f[uv.c],f[uv.d]);
        // A CPU worker can skip its 3D cloud volume if the entire scene
        // lies below the deck. Its unbounded rays still cross the layer.
        else if (!sky.rain.table) trans=latLongWeight(uv,sky.map);
        const float weight=trans*skyFade(s.y)*skyAttenuation()*(1.f-desaturation());
        if (weight>0.f) {
            const SkyPoint a=skyPoint(dir,s);
            Continuation c{1.f,0.f,0.f};
            V airColor=nonnegative(skyView(a));
            SP boundary=sp(0.f);
            if(dir.y<0.f) {
                const V ground=read3(params.camera+C_GROUND);
                if(maximum(ground)>0.f) {
                    c=continuation(dir.y);
                    if(sky.groundBands) {
                        const float lit=groundSun(dir,s);
                        boundary=boundaryTransfer(a,ground,lit,w);
                        airColor=airColor+ground*groundLight(a,lit);
                    }
                } else c.surface=horizonGain(dir.y);
            }
            airColor=airColor*c.surface;
            if(c.limb>0.f) airColor=airColor+nonnegative(skyView(limbPoint(a)))*c.limb;
            if(c.mean>0.f) airColor=airColor+nonnegative(diffuseSky())*(c.mean/PI);
            rgb=rgb-airColor*weight;
            for(int i=0;i<NW;++i) {
                float value=(skyTransfer(a,w.l[i])+boundary.v[i])*c.surface;
                if(c.limb>0.f) value+=skyTransfer(limbPoint(a),w.l[i])*c.limb;
                if(c.mean>0.f) value+=diffuseTransfer(sky.columns,sky.detailed?PHOTO_GROUPS:LIVE_GROUPS,w.l[i])*(c.mean/PI);
                result.v[i]+=extraterrestrial(sky.columns,w.l[i])*value*weight;
            }
        }
    }
    return result+unboundedSpectrum(OFF.rgbTable,rgb,w);
}

SG SP skySpectrum(V rgb,const Wavelengths w,V dir) {
    const auto& sky=params.sky;
    SP stars=sp(0.f);
    if(stellar::visible(sky,dir)) stars=stellar::spectrum(dir,w);
#if !defined(SG_FIXED_WALK) || defined(SG_PREPARE)
    if(sky.glow && dir.y>0.f) {
        const V strength=airglow::weights(sky,skyUV(sky,dir));
        if(maximum(strength)>0.f) {
            // Read the original dome instead of subtracting a bright
            // proxy from a much dimmer signal and losing precision.
            const V base=latLongColour(skyUV(sky,dir),sky.map);
            SP s=domeSpectrum(base,w,dir);
            graphics::Inputs in{};
            in.value=gray(1.f);
            for(int i=0;i<NW;i++) {
                in.wavelength=w.l[i];
                const V e=graphics::bound(graphics::evaluate(params.shaders,graphics::SkyBands,in),0.f,1.e4f);
                s.v[i]+=dot3(e,strength);
            }
            return s+stars;
        }
    }
#endif
    // The projected first order can be thousands of times brighter
    // than the underlying sky. Read the original residual directly.
    if(!spZero(stars) || sky.drops.amplitude) rgb=latLongColour(skyUV(sky,dir),sky.map);
    return domeSpectrum(rgb,w,dir)+stars;
}
} // namespace atmosphere
