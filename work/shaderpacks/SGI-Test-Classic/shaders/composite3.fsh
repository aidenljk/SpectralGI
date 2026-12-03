#version 120
#include "/lib/settings.glsl"
#include "/lib/common.glsl"
/* bloom add + depth of field around the screen centre's depth */
uniform sampler2D colortex0, colortex3, depthtex0;
uniform float viewWidth, viewHeight, centerDepthSmooth;
varying vec2 texcoord;
void main() {
    float focus = linearDepth(centerDepthSmooth), here = linearDepth(texture2D(depthtex0, texcoord).r);
    float blur = clamp(abs(here - focus) / max(focus, 1.0) * 0.6, 0.0, 1.0);
    vec2 px = 3.0 * blur / vec2(viewWidth, viewHeight);
    vec3 c = vec3(0.0);
    for (int i = 0; i < 8; ++i) { float a = float(i) * 0.785398; c += texture2D(colortex0, texcoord + vec2(cos(a), sin(a)) * px).rgb; }
    c /= 8.0;
    gl_FragData[0] = vec4(c + texture2D(colortex3, texcoord).rgb * 0.6, 1.0);
}
/* DRAWBUFFERS:0 */