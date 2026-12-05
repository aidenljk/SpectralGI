#version 120
#include "/lib/settings.glsl"
/* Uncharted 2 tonemap, warm grade, vignette, gamma */
uniform sampler2D colortex0;
uniform float aspectRatio, frameTimeCounter;
varying vec2 texcoord;
vec3 uncharted(vec3 x) { float A=0.15,B=0.50,C=0.10,D=0.20,E=0.02,F=0.30; return ((x*(A*x+C*B)+D*E)/(x*(A*x+B)+D*F))-E/F; }
void main() {
    vec3 c = texture2D(colortex0, texcoord).rgb * 2.0;
    c = uncharted(c) / uncharted(vec3(11.2));
    c *= vec3(1.06, 1.0, 0.92);
    vec2 v = texcoord - 0.5; v.x *= aspectRatio;
    c *= 1.0 - VIGNETTE * dot(v, v);
    gl_FragColor = vec4(pow(clamp(c, 0.0, 1.0), vec3(1.0 / 2.2)), 1.0);
}