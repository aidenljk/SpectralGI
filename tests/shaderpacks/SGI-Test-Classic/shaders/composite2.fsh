#version 120
#include "/lib/settings.glsl"
uniform sampler2D colortex3;
uniform float viewWidth, viewHeight;
varying vec2 texcoord;
void main() {
    vec3 sum = vec3(0.0);
    vec2 px = 4.0 / vec2(viewWidth, viewHeight);
    for (int x = -3; x <= 3; ++x) for (int y = -3; y <= 3; ++y)
        sum += texture2D(colortex3, texcoord + vec2(x, y) * px).rgb;
    gl_FragData[0] = vec4(sum / 49.0, 1.0);
}
/* DRAWBUFFERS:3 */