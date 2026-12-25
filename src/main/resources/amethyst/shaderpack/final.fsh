#version 120
// Adds bloom, then a gentle tone curve, warmer color and a vignette.
#include "/lib/common.glsl"

uniform sampler2D colortex0;
uniform sampler2D colortex1;
uniform float rainStrength;

varying vec2 texcoord;

void main() {
    vec3 color = texture2D(colortex0, texcoord).rgb;
    color += texture2D(colortex1, texcoord).rgb * 0.6;
    float l = luminance(color);
    color = mix(vec3(l), color, 1.12 - rainStrength * 0.2);
    color = color * (1.0 + color * 0.12) / (1.0 + color * 0.9) * 1.55;
    color *= vec3(1.03, 1.0, 0.96);
    vec2 centered = texcoord - 0.5;
    color *= 1.0 - dot(centered, centered) * 0.45;
    gl_FragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
}
