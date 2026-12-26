#pragma once
// Surface response to a shower. Sample 32 independent packets per
// square metre and second. Each carries a stratum of the *variance*
// of impact momentum. The resolved airborne streaks sample optical
// area instead. Film scrubbing, CPU and light paths share one field.
namespace shower {
SG bool receives(const SurfaceGrid& grid,V p) {
    const int at=columnAt(grid,p);
    if(at<0) return true;
    const auto& c=grid.columns[at];
    // A trough may move 109 mm below the static water line. Never
    // interpret that water plane as its own roof. A solid roof above
    // the nominal water level must still mask crests and troughs.
    if(fabsf(p.y-c.water)<.12f) return c.roof<=c.water+.075f;
    return c.roof<=p.y+.075f;
}
// The 2.8 mm reference packet has characteristic wavelength 31 mm,
// peak height about 0.1 mm at 800 ms. Use separate phase and group
// velocities from the gravity-capillary dispersion relation. A short
// launch delay represents the time taken by the crater to collapse.
template<bool D>
SG void ring(Slopes& s,float x,float z,float age,float k,float height) {
    const float t=fmaxf(age-.065f,0.f);
    const float capillary=7.25e-5f*k*k;
    const float omega=sqrtf(k*(9.80665f+capillary));
    const float group=(9.80665f+3.f*capillary)*(.5f/omega);
    const float radius=group*t,width=.042f+.021f*age;
    const float r2=x*x+z*z+2.5e-5f;
    if(r2>(radius+width)*(radius+width)) return;
    const float r=sqrtf(r2),a=r-radius,u=a/width;
    if(fabsf(u)>=1.f) return;
    const float fade=smooth01(age*(1.f/.085f))*(1.f-smooth01((age-.8f)*5.f));
    // Cylindrical spreading, effective viscous attenuation, finite
    // angular bandwidth. Higher frequencies lead the packet.
    const float envelope=height*fade*sqrtf(.87f/(age+.07f))*expf(1.456e-5f*k*k*(.8f-age));
    const float b=1.f-u*u,window=b*b*b,dw=-6.f*u*b*b/width;
    const float phase=(k+18.f*u)*a+(k*group-omega)*t+.25f*PI;
    const float slope=k+36.f*u;
    float sn,cs;
    sincosf(phase,&sn,&cs);
    const float g=envelope*(window*slope*cs+dw*sn)/r;
    s.x+=g*x; s.z+=g*z;
    if constexpr(D) {
        const float d2w=(30.f*u*u-6.f)*b/(width*width);
        const float h=envelope*((d2w-slope*slope*window)*sn+(2.f*slope*dw+window*36.f/width)*cs);
        const float q=(h-g)/r2;
        s.xx+=g+q*x*x; s.xz+=q*x*z; s.zx+=q*x*z; s.zz+=g+q*z*z;
    }
}
}

template<bool D>
SG_OPTICAL void rainRipples(Slopes& s,V p,const WaveField& f) {
    if(!(f.rain>0.f) || !shower::receives(f.surface,p)) return;
    const float x=4.f*(p.x+f.driftX),z=4.f*(p.z+f.driftZ);
    const int cx=int(floorf(x)),cz=int(floorf(z));
    const unsigned tx=unsigned(cx)+unsigned(f.cellX)*4u,tz=unsigned(cz)+unsigned(f.cellZ)*4u;
    const float fract=f.clock-floorf(f.clock);
    // Each packet stays within .25 m of its centre throughout its life.
    // Sample the full jittered cell and independently stagger both events.
    #pragma unroll 1
    for(int j=-1;j<=1;j++) {
        #pragma unroll 1
        for(int i=-1;i<=1;i++) {
            const unsigned cell=hash32((tx+unsigned(i))*0x85ebca6bu^(tz+unsigned(j))*0xc2b2ae35u);
            #pragma unroll
            for(unsigned event=0;event<2;event++) {
                const float phase=fract+float((cell>>(16u*event))&65535u)*(1.f/65536.f);
                const unsigned second=(unsigned(f.clock)+unsigned(phase))%WEATHER_CYCLE;
                const float age=phase-float(unsigned(phase));
                const unsigned seed=hash32(cell^((second*2+event)+1u)*0x9e3779b9u);
                const float dx=((x-cx)-i-(seed&4095u)*(1.f/4096.f))*.25f;
                const float dz=((z-cz)-j-((seed>>12)&4095u)*(1.f/4096.f))*.25f;
                const float bound=.043f+.211f*age;
                if(dx*dx+dz*dz>bound*bound) continue;
                const float k=176.f+48.f*((seed>>24)&15u)*(1.f/15.f);
                const float weight=(.5f+((seed>>28)+.5f)*(1.f/16.f))*.960913f;
                // Scale by the rain fraction at the impact site. All
                // points and derivatives on one ring share its energy.
                const float wet=f.climate?f.climate->weight(climate::Rain,p.x-dx,p.y,p.z-dz):1.f;
                if(wet>0.f) shower::ring<D>(s,dx,dz,age,k,.0001f*f.rain*weight*sqrtf(wet));
            }
        }
    }
}
