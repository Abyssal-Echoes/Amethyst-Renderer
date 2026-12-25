#version 120
// Shows the shadow map in the lower-left corner over the normal image, for checking the shadow pass.
uniform sampler2D gcolor;
uniform sampler2D shadowtex0;
uniform sampler2D shadowcolor0;
varying vec2 texcoord;

void main() {
    vec3 color = texture2D(gcolor, texcoord).rgb;
    vec2 corner = texcoord / 0.4;
    if (corner.x < 1.0 && corner.y < 1.0) {
        float depth = texture2D(shadowtex0, corner).r;
        color = vec3(1.0 - depth) * 4.0;
    } else if (corner.x < 2.0 && corner.y < 1.0) {
        color = texture2D(shadowcolor0, corner - vec2(1.0, 0.0)).rgb;
    }
    gl_FragColor = vec4(color, 1.0);
}
