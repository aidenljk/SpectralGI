#version 330 compatibility
/* RENDERTARGETS: 0 */
uniform sampler2D colortex0;
uniform int isEyeInWater;
uniform vec3 sunPosition;
in vec2 texCoord;
layout(location = 0) out vec4 outColor;
void main() {
    vec3 c = texture(colortex0, texCoord).rgb;
    float l = dot(c, vec3(0.2126, 0.7152, 0.0722));
    c = mix(vec3(l), c, 1.35);                      // saturation
    outColor = vec4(pow(max(c, 0.0), vec3(1.0 / 2.2)), 1.0);
}