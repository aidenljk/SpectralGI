#version 120
/* a deferred LIGHTING pass: it reads the pack's G-buffer and shadow map. SpectralGI must leave it out (if it ran, red). */
uniform sampler2D colortex0;
uniform sampler2D colortex2;      // normals (gbuffers_*)
uniform sampler2DShadow shadowtex0;
varying vec2 texcoord;
void main() {
    vec3 n = texture2D(colortex2, texcoord).xyz;
    float s = shadow2D(shadowtex0, vec3(texcoord, 0.5)).x;
    gl_FragData[0] = vec4(1.0, 0.0, 0.0, 1.0) * (1.0 + 0.001 * s * n.x);
}
/* DRAWBUFFERS:0 */