#pragma once
// Falling liquid sheets and the area of whitewater at their feet.
// All signals live on world surfaces, including when queried in reverse.
// A snapshot supplies the clock. There is no dependence on frame rate,
// rendering order, a previous frame, or the rate at which chunks arrive.
namespace cascade {
struct Range { unsigned first,last; };
SG Range range(V p,const WaveField& f) {
    if(!f.falls.offset) return {};
    const int x=int(floorf((p.x-f.surface.x)/FALL_TILE)),z=int(floorf((p.z-f.surface.z)/FALL_TILE));
    const unsigned n=unsigned(f.falls.tiles);
    if(unsigned(x)>=n || unsigned(z)>=n) return {};
    const unsigned i=unsigned(z)*n+x;
    return {f.falls.offset[i],f.falls.offset[i+1]};
}

constexpr float gravity=9.80665f,launchSpeed=1.65f;
SG float speed(float drop) { return sqrtf(launchSpeed*launchSpeed+2.f*gravity*fmaxf(0.f,drop)); }
SG float travel(float drop) { return 2.f*fmaxf(0.f,drop)/(launchSpeed+speed(drop)); }
SG float strength(const Cascade& c) { return sat((speed(c.crest-c.pool)-3.f)*.099f); }
SG bool alongX(const Cascade& c) { return c.axis==1 || c.axis==-1; }
SG float sign(const Cascade& c) { return c.axis<0?-1.f:1.f; }
SG float across(const Cascade& c,V p,const SurfaceGrid& g) { return alongX(c)?p.z-g.z:p.x-g.x; }
SG float outward(const Cascade& c,V p,const SurfaceGrid& g) {
    return sign(c)*((alongX(c)?p.x-g.x:p.z-g.z)-c.edge);
}
// Wrap world positions on an integer period. Use the fractional floating
// origin separately to preserve sub-block detail at extreme coordinates.
SG float lateral(const Cascade& c,V p,const WaveField& f) {
    return alongX(c)?p.z+f.driftZ+float(f.cellZ&63):p.x+f.driftX+float(f.cellX&63);
}
SG float fraction(float x) { return x-floorf(x); }
SG float periodic(float x) { return x-64.f*floorf(x/64.f); }
SG float randomCell(int x,int y) {
    return float(hash32(unsigned(x&63)*0x9e3779b9u ^ unsigned(y&63)*0x85ebca6bu)>>8)*(1.f/16777216.f);
}
SG float noise(float x,float y) {
    const int i=int(floorf(x)),j=int(floorf(y));
    const float u=smooth01(x-i),v=smooth01(y-j);
    const float a=randomCell(i,j),b=randomCell(i+1,j),c=randomCell(i,j+1),d=randomCell(i+1,j+1);
    const float top=a+u*(b-a),bottom=c+u*(d-c);
    return top+v*(bottom-top);
}

SG bool onSheet(const Cascade& c,V p,V n,const SurfaceGrid& g) {
    const float coord=across(c,p,g);
    return fabsf(alongX(c)?n.x:n.z)>.99f && p.y<=c.crest+.18f && p.y>=c.pool-.15f &&
        coord>=c.start-.001f && coord<=c.end+.001f && fabsf(outward(c,p,g))<.016f;
}
// A periodic disturbance at the lip is advected in flight-time coordinates.
// d(t-flight)/dy=1/v. Vertical spacing grows with speed while the lateral
// spacing stays constant. The same profile serves both sides of the sheet.
template<bool D>
SG V sheetNormal(V p,V n,const WaveField& f,const Cascade& c,V& nx,V& ny,V& nz) {
    const float drop=fmaxf(0.f,c.crest-p.y),inv=1.f/speed(drop);
    // Frequencies are integer multiples of 1/8 Hz and 1/4 per block.
    // Reduce the two coordinates separately before forming derivatives.
    const float t=8.f*fraction(f.clock*.125f)-travel(drop);
    const float u=4.f*fraction(lateral(c,p,f)*.25f);
    float du=0,dy=0,duu=0,duy=0,dyy=0;
    for(int i=0;i<5;++i) {
        const float k=i==0?1.25f:i==1?-2.25f:i==2?4.f:i==3?-7.5f:12.f;
        const float hz=i==0?2.875f:i==1?4.375f:i==2?6.5f:i==3?9.25f:14.25f;
        const float a=i==0?.011f:i==1?.0075f:i==2?.0052f:i==3?.0027f:.0012f;
        const float phase=2.f*PI*(k*u+hz*t)+i*1.912f;
        const float grad=2.f*PI*a*cosf(phase);
        du+=grad*k;
        dy+=grad*hz*inv;
        if constexpr(D) {
            const float h=-4.f*PI*PI*a*sinf(phase);
            duu+=h*k*k;
            duy+=h*k*hz*inv;
            dyy+=h*hz*hz*inv*inv;
        }
    }
    const float swell=.58f+.48f*smooth01(drop);
    const V tangent=alongX(c)?vec(0,0,1):vec(1,0,0);
    const V slope=vec(0,dy,0)+tangent*du;
    const float side=sign(c)*(alongX(c)?n.x:n.z);
    const V g=n-slope*(side*swell),m=unit(g);
    if constexpr(D) {
        // d(1/v)/dy = g0/v^3. A vertical sheet has a y derivative
        // even though a horizontal wave field normally has none.
        dyy+=dy*gravity*inv*inv;
        const float a=sat(drop),ds=-2.88f*a*(1.f-a);
        const V gu=(vec(0,duy,0)+tangent*duu)*(-side*swell);
        const V gy=((vec(0,dyy,0)+tangent*duy)*swell+slope*ds)*(-side);
        const float len=rsqrtf(dot3(g,g));
        const V mu=(gu-m*dot3(m,gu))*len;
        if(alongX(c)) nz=mu; else nx=mu;
        if(drop>0.f) ny=(gy-m*dot3(m,gy))*len;
    }
    return m;
}
template<bool D>
SG_WATER_CALL V normal(V p,V n,const WaveField& f,Range r,V& nx,V& ny,V& nz) {
    for(unsigned i=r.first;i<r.last;++i) {
        const auto& c=f.falls.sheets[i];
        if(onSheet(c,p,n,f.surface)) return sheetNormal<D>(p,n,f,c,nx,ny,nz);
    }
    return n;
}

// Restrict a footprint to the receiving pool. Check the columns on the
// way to the lip as well, so a wall separates neighbouring bodies of water.
SG bool connected(const Cascade& c,V p,const SurfaceGrid& g,float u) {
    const float v=c.edge+.12f*sign(c);
    const V from=vec(g.x+(alongX(c)?v:u),c.pool,g.z+(alongX(c)?u:v));
    const V d=p-from;
    const int steps=1+int(2.f*fmaxf(fabsf(d.x),fabsf(d.z)));
    for(int i=0;i<=steps;++i) {
        const int at=columnAt(g,from+d*(float(i)/steps));
        if(at<0 || fabsf(g.columns[at].water-c.pool)>.43f) return false;
    }
    return true;
}
SG bool footprint(const Cascade& c,V p,const SurfaceGrid& g) {
    if(fabsf(p.y-c.pool)>.43f) return false;
    const float x=outward(c,p,g),u=across(c,p,g);
    return x>=-.01f && x<FALL_RANGE && u>c.start-FALL_RANGE && u<c.end+FALL_RANGE;
}

// Subpixel whitewater. Independent pockets with an expected intercept
// count tau cover 1-exp(-tau) of the surface. This is a passive mixture
// of a rough scattering patch and the original dielectric, not emission.
// The fields below are artistic controls for the column density. Transport
// uses the same reciprocal fraction in both directions and at every LOD.
SG float bubbleCover(float density) {
    return 1.f-expf(-fmaxf(0.f,density));
}
SG_WATER_CALL float bubbles(V p,V n,const WaveField& f,Range r) {
    const float clock=periodic(f.clock);
    float density=0.f;
    for(unsigned i=r.first;i<r.last;++i) {
        const auto& c=f.falls.sheets[i];
        const float u=periodic(lateral(c,p,f));
        const float power=strength(c);
        if(fabsf(n.y)<.1f) {
            if(!onSheet(c,p,n,f.surface)) continue;
            const float drop=fmaxf(0.f,c.crest-p.y),t=clock-travel(drop);
            const float broad=noise(3.f*u,4.f*t),streak=noise(16.f*u+broad,12.f*t);
            const float fine=noise(48.f*u+2.f*streak,48.f*t);
            const float froth=noise(109.f*u+2.f*fine,141.f*t+2.f*broad);
            const float gas=.32f*broad+.36f*streak+.21f*fine+.11f*froth;
            const float churn=1.f-smooth01((p.y-c.pool)*1.22f);
            const float air=(.16f+.84f*smooth01(drop*.36f))*(.35f+.65f*power);
            const float thread=smooth01((gas-.39f)*2.32f);
            density=fmaxf(density,air*(thread*thread*(.18f+.73f*froth)+
                                      churn*gas*(.27f+.95f*fine)));
        } else if(fabsf(n.y)>.65f && footprint(c,p,f.surface)) {
            const float x=outward(c,p,f.surface),a=across(c,p,f.surface);
            const float v=clampf(a,c.start+.02f,c.end-.02f);
            const float radial=sqrtf(x*x+(a-v)*(a-v));
            if(radial>2.75f || !connected(c,p,f.surface,v)) continue;
            const float distance=radial*(1.7f-.65f*power);
            const float phase=distance*.82f-clock;
            const float eddy=noise(2.f*u,2.f*phase);
            const float bubbles=noise(9.f*u+eddy*3.f,7.f*phase+eddy);
            const float foam=noise(36.f*u,34.f*phase+3.f*bubbles);
            const float froth=noise(98.f*u+5.f*bubbles,77.f*phase+4.f*foam);
            const float gas=.32f*eddy+.29f*bubbles+.22f*foam+.17f*froth;
            const float swell=1.f-smooth01(.54f*distance);
            const float island=smooth01(3.3f*(gas-.69f+.36f*swell));
            const float air=(.3f+.7f*power)*swell;
            density=fmaxf(density,air*island*(.33f+.82f*foam+.73f*froth));
        }
    }
    return bubbleCover(density);
}

// Inverse-transformed normals in the parcel's three 10-bit fields.
SG V sprayGradient(unsigned c) {
    return vec(float(c&1023u),float((c>>10)&1023u),float(c>>20))-gray(511.f);
}

// Contract the hit face about the centre until its worst signed clearance
// exceeds floating-point error. Preserve the true optical line if it meets
// that contracted triangle. Otherwise clip the lateral move to its edges.
// The first accepted point lies at tmin, even on a short grazing chord.
SG_WATER_CALL V insideDrop(const Quad& q,unsigned tri,V p,V n,V dir) {
    const V centre=vec(q.v[2].v,q.v[3].u,q.v[3].v);
    const float world=fmaxf(fabsf(p.x),fmaxf(fabsf(p.y),fabsf(p.z)));
    const float scale=clampf(.000060f*world,.0015f,.12f);
    const V inward=(centre-p)*scale;
    const float travel=dot3(n,inward)/fminf(-1.e-7f,dot3(n,dir));
    const V move=dir*travel-inward;
    auto clip=[&](const Vertex& a,const Vertex& b) {
        const V x=vec(a.x,a.y,a.z),e=vec(b.x,b.y,b.z)-x;
        const V g=cross3(n,e);
        const float change=dot3(g,move);
        if(change>=0.f) return 1.f;
        const float room=dot3(g,p-x)*(1.f-scale);
        return sat(-room/change);
    };
    const Vertex &a=q.v[0],&b=q.v[1+tri],&c=q.v[2+tri];
    const float k=fminf(clip(a,b),fminf(clip(b,c),clip(c,a)));
    if(k>=1.f) return p+dir*(travel-TRACE_NEAR);
    return p+(inward+move*k-dir*TRACE_NEAR);
}

// All faces of an airborne parcel share this record. Back up
// ballistically, but never borrow motion from a different launch in the
// same slot after a cut, rewind across a birth or the end of a flight.
SG V sprayMotion(const Quad& q,float dt) {
    const float before=q.v[1].v-dt;
    if(fabsf(dt)>.2f || before<0.f || before>q.v[2].u) return gray(0.f);
    return vec(q.v[0].u,q.v[0].v+.5f*gravity*dt,q.v[1].u)*(-dt);
}

// Stationary impact forcing on a gravity-capillary surface. Each section
// of the lip drives outgoing waves with its own fixed phase. The radial
// envelope and its two derivatives vanish at the edge of support. Return
// the same displacement, gradient and Hessian for the mesh, optics and
// specular-connection solver, independent of the selected time step.
template<bool Derivatives,bool Height>
SG_WATER_CALL float impact(Slopes& s,V p,const WaveField& f,Range r,float rate) {
    float height=0.f;
    for(unsigned i=r.first;i<r.last;++i) {
        const auto& c=f.falls.sheets[i];
        if(!footprint(c,p,f.surface)) continue;
        const float u=across(c,p,f.surface),x=outward(c,p,f.surface);
        const float a=strength(c);
        const int first=max(int(c.start),int(floorf(u-FALL_RANGE)));
        const int end=min(int(c.end),int(ceilf(u+FALL_RANGE)));
        for(int j=first;j<end;++j) {
            const float v=float(j)+.5f,along=u-v;
            const float rad2=x*x+along*along+.018f;
            if(rad2>=FALL_RANGE*FALL_RANGE || !connected(c,p,f.surface,v)) continue;
            const float radius=sqrtf(rad2),z=1.f-radius/FALL_RANGE,m=z*z*z;
            const float dx=alongX(c)?x*sign(c):along,dz=alongX(c)?along:x*sign(c);
            const float root=lateral(c,p,f)-along;
            const int site=int(floorf(root));
            for(int band=0;band<3;++band) {
                const float hz=band==0?1.1875f:band==1?1.8125f:2.34375f;
                const float omega=2.f*PI*hz,k0=omega*omega/gravity;
                const float k=omega*omega/(gravity+7.25e-5f*k0*k0);
                const float amp=a*(band==0?.019f:band==1?.008f:.0038f);
                const float phase=2.f*PI*randomCell(site,19+11*band);
                float sn,cs;
                sincosf(k*radius+phase-omega*periodic(f.clock),&sn,&cs);
                if constexpr(Height) {
                    height+=amp*m*sn*smooth01(2.f*(1.f-k/(PI*rate)));
                } else {
                    const float dm=-3.f*z*z/FALL_RANGE;
                    const float h=amp*(dm*sn+k*m*cs)/radius;
                    s.x+=h*dx; s.z+=h*dz;
                    if constexpr(Derivatives) {
                        const float d2=6.f*z/(FALL_RANGE*FALL_RANGE);
                        const float dd=amp*((d2-k*k*m)*sn+2.f*k*dm*cs);
                        const float radial=(dd-h)/rad2;
                        s.xx+=h+radial*dx*dx; s.xz+=radial*dx*dz;
                        s.zx+=radial*dz*dx; s.zz+=h+radial*dz*dz;
                    }
                }
            }
        }
    }
    return height;
}
} // namespace cascade
