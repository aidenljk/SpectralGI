#pragma once

// Completeness of a streamed *camera* view. A hole in an archive is not
// a medium, a light or a surface. The renderer can still hit the underlying
// triangles from a shadow ray, a reflection or a user-issued geometry probe.
namespace landscape {
SG bool active() {
    return params.camera[C_HORIZON]>0.f && params.sky.map && params.camera[C_UNDERWATER]<.5f;
}
SG bool captured() {
    return (unsigned(params.camera[C_FEATURES])&LANDSCAPE_EXTENT) && active();
}

SG float range(V direction) {
    float t=atan2f(direction.z,direction.x)*(HORIZON_RANGES/(2.f*PI));
    if(t<0.f) t+=HORIZON_RANGES;
    const int a=min(int(t),HORIZON_RANGES-1),b=a+1==HORIZON_RANGES?0:a+1;
    const float* table=params.camera+C_RANGES;
    return fmaxf(params.camera[C_HORIZON],table[a]+(table[b]-table[a])*(t-a));
}

// A streaming boundary hides the cut end of the ground. It is not
// extinction in the air. A rising ray can see a complete silhouette
// above a missing column: dissolving that hit into the dome projects
// distant clouds, stars and even the sun through the mountainside.
// Keep the horizontal aperture, with a small angular shoulder to avoid
// a line across the terrain as the eye crosses the ridge. The whole
// remaining ray must be below cloud base before we can blend with the
// dome. This includes the reverse view from above the cloud deck.
SG float groundWeight(V direction,float distance) {
    float ground=1.f-smooth01(direction.y*40.f);
    if(params.sky.cloud) {
        const float base=params.camera[C_CLOUD_BASE]-28.f*sat(params.camera[C_RAIN])-params.camera[1];
        const float high=fmaxf(distance*direction.y,4200.f*direction.y);
        ground*=smooth01((base-high)*.125f);
    }
    return ground;
}

// Avoid atan2 for the common case of a short segment.
SG float fade(V direction,float distance) {
    const float projected=distance*sqrtf(direction.x*direction.x+direction.z*direction.z);
    if(projected<=.82f*params.camera[C_HORIZON]) return 0.f;
    const float ground=groundWeight(direction,distance);
    if(ground<=0.f) return 0.f;
    return ground*smooth01((projected/range(direction)-.82f)*(1.f/.18f));
}
// The sector bound is deliberately conservative. Applying it to every
// installed surface can project the sky onto an intact ridge hundreds
// of metres from the first gap. Prefer the local distance to that gap
// where a game has provided its residency field, including side edges.
SG float inset(const TerrainEdge& edge,float x,float z) {
    x=(x-edge.x)*(1.f/16.f);
    z=(z-edge.z)*(1.f/16.f);
    const int n=edge.side;
    if (!(x>=0.f && z>=0.f && x<n-1 && z<n-1)) return 0.f;
    const int u=int(x),v=int(z);
    const unsigned char* d=edge.distance+v*n+u;
    const float a=d[0]+(int(d[1])-d[0])*(x-u);
    const float b=d[n]+(int(d[n+1])-d[n])*(x-u);
    return a+(b-a)*(z-v);
}

// The game's range is a conservative LOWER bound on contiguous
// residency, unlike the explicit aperture of a captured scene. Start
// hiding unsupported columns past that radius. Starting the fade
// inside it slices even a complete mountain at eye level.
SG float streamedFade(V direction,float distance,const TerrainEdge& edge) {
    const float projected=distance*sqrtf(direction.x*direction.x+direction.z*direction.z);
    if(projected<=params.camera[C_HORIZON]) return 0.f;
    if(edge.distance) {
        const float margin=inset(edge,params.camera[0]+distance*direction.x,
                                     params.camera[2]+distance*direction.z);
        const float width=clampf(.065f*projected,24.f,64.f);
        if(margin>=width) return 0.f;
        const float outer=smooth01((projected-params.camera[C_HORIZON])/32.f);
        return outer*groundWeight(direction,distance)*(1.f-smooth01(margin/width));
    }
    const float reach=range(direction);
    if(projected<=reach) return 0.f;
    return groundWeight(direction,distance)*smooth01((projected-reach)/fmaxf(64.f,.28f*reach));
}
SG float streamedFade(V direction,float distance) {
    return streamedFade(direction,distance,params.terrain);
}
// A surface can have the very same normal and depth in two frames
// but gain or lose a large sky contribution when adjacent columns
// stream in. Compare both fields at the same world point. A distant
// upload must not reset nearby indirect illumination.
SG bool changed(V direction,float distance) {
    if(!params.edgeChanged || distance<=params.camera[C_HORIZON]) return false;
    const float a=streamedFade(direction,distance,params.previousTerrain);
    const float b=streamedFade(direction,distance,params.terrain);
    return fabsf(a-b)>1.f/255.f;
}
SG V environment(V d) {
    return skyRadiance(d)+keyRadiance(keyLight(),d,cameraOrigin());
}
} // namespace landscape
