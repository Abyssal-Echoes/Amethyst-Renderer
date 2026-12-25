#version 120
uniform sampler2D colortex0;
uniform sampler2D colortex2;
varying vec2 texcoord;
void main() {
    vec3 color = texture2D(colortex0, texcoord).rgb;
    // Bottom-left: the normals the terrain program wrote, at full size.
    if (texcoord.x < 0.4 && texcoord.y < 0.4) {
        color = texture2D(colortex2, texcoord).rgb;
    }
    gl_FragColor = vec4(color, 1.0);
}
