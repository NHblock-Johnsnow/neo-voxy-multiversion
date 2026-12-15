#version 330 core

#import <voxy:util/depthutils.glsl>
out vec2 UV;
void main() {
    gl_Position = vec4(vec2(gl_VertexID&1, (gl_VertexID>>1)&1) * 2 - 1, FAR, 1);
#if defined(USE_REVERSE_Z) && !defined(USE_ZERO_ONE_DEPTH)
    // 反向深度的远端窗口值0对应裁剪坐标-1。
    gl_Position.z = -1.0;
#endif
    UV = gl_Position.xy*0.5+0.5;
}