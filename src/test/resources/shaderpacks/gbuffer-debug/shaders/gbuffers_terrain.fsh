#version 120
uniform sampler2D texture;
uniform sampler2D lightmap;
varying vec2 texcoord;
varying vec2 lmcoord;
varying vec4 color;
varying vec3 normal;
void main() {
    vec4 albedo = texture2D(texture, texcoord) * color;
    /* DRAWBUFFERS:02 */
    gl_FragData[0] = vec4(albedo.rgb * texture2D(lightmap, lmcoord).rgb, albedo.a);
    gl_FragData[1] = vec4(normal * 0.5 + 0.5, 1.0);
}
