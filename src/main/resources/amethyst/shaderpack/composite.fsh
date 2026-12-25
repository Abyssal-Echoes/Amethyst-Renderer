#version 120
// Sun shadows from the shadow map, ambient occlusion from the depth buffer, and light shafts toward the sun.
#include "/lib/common.glsl"

uniform sampler2D gcolor;
uniform sampler2D depthtex0;
uniform sampler2D noisetex;
uniform vec3 sunPosition;
uniform mat4 gbufferProjection;
uniform mat4 gbufferProjectionInverse;
uniform float viewWidth;
uniform float viewHeight;
uniform float far;
uniform float rainStrength;
uniform int isEyeInWater;
uniform float sunAngle;
uniform sampler2D shadowtex0;
uniform mat4 gbufferModelViewInverse;
uniform mat4 shadowModelView;
uniform mat4 shadowProjection;
uniform vec3 shadowLightPosition;

const int shadowMapResolution = 2048;
const float shadowDistance = 128.0;
const float sunPathRotation = -25.0;

varying vec2 texcoord;

float occlusion(vec3 position, float depth) {
    if (depth >= 1.0) {
        return 1.0;
    }
    vec2 jitter = texture2D(noisetex, gl_FragCoord.xy / 256.0).rg;
    float radius = clamp(0.6 / -position.z, 0.002, 0.04);
    float total = 0.0;
    for (int i = 0; i < 8; i++) {
        float a = (float(i) + jitter.x) * 2.39996;
        float r = radius * (float(i) + jitter.y + 0.5) / 8.0;
        vec2 offset = vec2(cos(a), sin(a)) * r * vec2(viewHeight / viewWidth, 1.0);
        float sampleDepth = texture2D(depthtex0, texcoord + offset).r;
        vec3 point = viewPosition(texcoord + offset, sampleDepth);
        vec3 delta = point - position;
        float distance = length(delta);
        float closer = clamp(delta.z / max(distance, 0.001), 0.0, 1.0);
        total += closer * clamp(1.5 - distance * 0.5, 0.0, 1.0);
    }
    return clamp(1.0 - total / 8.0 * 1.3, 0.0, 1.0);
}

// How much direct light reaches a point: 1 in light, 0 in full shadow.
float sunlight(vec3 position, float depth) {
    if (depth >= 1.0) {
        return 1.0;
    }
    vec3 normal = normalize(cross(dFdx(position), dFdy(position)));
    if (dot(normal, position) > 0.0) {
        normal = -normal;
    }
    float facing = dot(normal, normalize(shadowLightPosition));
    // Faces turned from the light are already darkened by the game's own shading.
    if (facing <= 0.05) {
        return 1.0;
    }
    float distance = length(position);
    // Pushing the point off its surface keeps surfaces from shadowing themselves.
    vec3 lifted = position + normal * (0.03 + distance * 0.002);
    vec3 player = (gbufferModelViewInverse * vec4(lifted, 1.0)).xyz;
    vec4 clip = shadowProjection * (shadowModelView * vec4(player, 1.0));
    vec3 coord = clip.xyz / clip.w * 0.5 + 0.5;
    if (coord.x <= 0.0 || coord.y <= 0.0 || coord.x >= 1.0 || coord.y >= 1.0 || coord.z >= 1.0) {
        return 1.0;
    }
    float texel = 1.0 / float(shadowMapResolution);
    float angle = texture2D(noisetex, gl_FragCoord.xy / 256.0).r * 6.2832;
    mat2 spin = mat2(cos(angle), sin(angle), -sin(angle), cos(angle));
    float lit = 0.0;
    for (int i = 0; i < 8; i++) {
        float a = float(i) * 2.39996;
        vec2 offset = spin * vec2(cos(a), sin(a)) * sqrt((float(i) + 0.5) / 8.0) * 1.5 * texel;
        lit += step(coord.z - 0.0002, texture2D(shadowtex0, coord.xy + offset).r);
    }
    lit /= 8.0;
    float fade = clamp((shadowDistance - length(player)) / 16.0, 0.0, 1.0);
    return mix(1.0, lit, fade);
}

vec3 shafts(vec3 color) {
    vec4 clip = gbufferProjection * vec4(sunPosition, 1.0);
    if (clip.w <= 0.0 || sunAngle > 0.5) {
        return vec3(0.0);
    }
    vec2 sun = clip.xy / clip.w * 0.5 + 0.5;
    vec2 stride = (sun - texcoord) / 24.0;
    vec2 coord = texcoord + stride * texture2D(noisetex, gl_FragCoord.xy / 256.0).b;
    float light = 0.0;
    for (int i = 0; i < 24; i++) {
        light += step(1.0, texture2D(depthtex0, clamp(coord, 0.0, 1.0)).r);
        coord += stride;
    }
    float fade = clamp(1.0 - length((sun - 0.5) * vec2(viewWidth / viewHeight, 1.0)) * 0.9, 0.0, 1.0);
    float strength = light / 24.0 * fade * (1.0 - rainStrength) * sin(sunAngle * 3.14159);
    return vec3(1.0, 0.86, 0.66) * strength * 0.35;
}

void main() {
    vec3 color = texture2D(gcolor, texcoord).rgb;
    float depth = texture2D(depthtex0, texcoord).r;
    vec3 position = viewPosition(texcoord, depth);
    // By day shadows are deep; at dawn, dusk, in rain and by moonlight they fade.
    float strength = (sunAngle < 0.5 ? 0.5 : 0.2) * clamp(abs(sin(sunAngle * 6.2832)) * 4.0, 0.0, 1.0)
        * (1.0 - rainStrength * 0.8);
    color *= 1.0 - strength * (1.0 - sunlight(position, depth));
    float ao = occlusion(position, depth);
    color *= mix(1.0, ao, 0.85);
    if (isEyeInWater == 0) {
        color += shafts(color);
    }
    /* DRAWBUFFERS:0 */
    gl_FragData[0] = vec4(color, 1.0);
}
