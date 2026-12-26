#version 330 core
/* RENDERTARGETS: 0 */
uniform float wetness, rainStrength, thunderStrength, frameTimeCounter, frameTime;
uniform float centerDepthSmooth;
uniform sampler2D depthtex0, colortex0, noisetex;
out vec4 result;
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    if (p.x == 0) result = vec4(rainStrength, wetness, thunderStrength, 1.0);
    else if (p.x == 1) result = vec4(frameTimeCounter / 10.0, frameTime, centerDepthSmooth, 1.0);
    else if (p.x == 2) result = vec4(texelFetch(depthtex0, p, 0).r, 0.0, 0.0, 1.0);
    else if (p.x == 3) result = vec4(texelFetch(colortex0, p, 0).rgb, 1.0);
    else result = texelFetch(noisetex, p, 0);
}
