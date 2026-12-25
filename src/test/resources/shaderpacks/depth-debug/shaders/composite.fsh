#version 120
// Left half: the image. Right half: linear depth, white at 1024 blocks. A red line marks 16 blocks.
uniform sampler2D gcolor;
uniform sampler2D gdepthtex;
uniform float near, far;
uniform mat4 gbufferProjectionInverse;
varying vec4 texcoord;
void main() {
    vec3 color = texture2D(gcolor, texcoord.st).rgb;
    if (texcoord.s > 0.5) {
        float depth = texture2D(gdepthtex, texcoord.st).r;
        vec4 view = gbufferProjectionInverse * vec4(texcoord.st * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
        float distance = -view.z / view.w;
        color = vec3(clamp(distance / 1024.0, 0.0, 1.0));
        if (abs(distance - 16.0) < 0.3) {
            color = vec3(1.0, 0.0, 0.0);
        }
        if (depth >= 1.0) {
            color = vec3(0.2, 0.4, 1.0);
        }
    }
/* DRAWBUFFERS:0 */
    gl_FragData[0] = vec4(color, 1.0);
}
