#version 120
uniform sampler2D colortex0;
varying vec2 texcoord;
void main() { gl_FragData[0] = vec4(0.0, 0.0, 1.0, 1.0); }   /* disabled by shaders.properties: if it ran, blue */
/* DRAWBUFFERS:0 */