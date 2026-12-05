#version 120
#include "/lib/settings.glsl"
#include "lib/common.glsl"
/* bright pass for bloom */
/*
const int colortex3Format = RGBA16F;
*/
uniform sampler2D colortex0;
varying vec2 texcoord;
void main() {
    vec3 c = texture2D(colortex0, texcoord).rgb;
    gl_FragData[0] = vec4(max(c - 0.9, 0.0), 1.0);
}
/* DRAWBUFFERS:3 */