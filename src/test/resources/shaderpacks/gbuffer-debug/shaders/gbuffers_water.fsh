#version 120
uniform sampler2D texture;
varying vec2 texcoord;
varying vec4 glcolor;
void main() {
    /* DRAWBUFFERS:0 */
    gl_FragData[0] = vec4(1.0, 0.0, 0.0, 0.6);
}
