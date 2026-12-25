#version 120
// Bright parts of the image, blurred into colortex1 for bloom.
#include "/lib/common.glsl"

uniform sampler2D colortex0;
uniform float viewWidth;
uniform float viewHeight;

varying vec2 texcoord;

void main() {
    vec2 pixel = 1.0 / vec2(viewWidth, viewHeight) * 3.0;
    vec3 sum = vec3(0.0);
    float weights = 0.0;
    for (int x = -3; x <= 3; x++) {
        for (int y = -3; y <= 3; y++) {
            vec3 color = texture2D(colortex0, texcoord + vec2(x, y) * pixel).rgb;
            float weight = exp(-float(x * x + y * y) / 6.0);
            sum += color * max(luminance(color) - 0.7, 0.0) * weight;
            weights += weight;
        }
    }
    /* DRAWBUFFERS:1 */
    gl_FragData[0] = vec4(sum / weights, 1.0);
}
