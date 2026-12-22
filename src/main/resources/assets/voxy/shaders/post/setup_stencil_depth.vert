#version 450 core
#import <voxy:util/depthutils.glsl>
layout(location = 5) uniform vec4 nativeDepthPad;
layout(location = 10) uniform int boundaryGuardPass;
layout(location = 16) uniform mat4 nativeMvp;
layout(location = 17) uniform vec4 boxes[128];
out vec2 UV;
flat out vec3 center;
flat out vec3 extent;

void main() {
    vec2 corner = vec2(gl_VertexID & 1, (gl_VertexID >> 1) & 1) * 2.0 - 1.0;
    vec2 p = corner;
    if (boundaryGuardPass == 3) {
        center = boxes[gl_InstanceID * 2].xyz;
        extent = boxes[gl_InstanceID * 2 + 1].xyz;
        vec4 c = nativeMvp * vec4(center, 1.0);
        vec4 r = abs(nativeMvp[0]) * extent.x + abs(nativeMvp[1]) * extent.y + abs(nativeMvp[2]) * extent.z;
        // 跨越相机平面时保留全屏范围，片元阶段仍按真实深度过滤。
        if (c.w > r.w + 1e-5) {
            vec2 edge = c.xy + corner * r.xy;
            p = clamp(edge / (c.w - sign(edge * corner) * r.w) + corner * nativeDepthPad.zw, -1.0, 1.0);
        }
    }
    gl_Position = vec4(p, FAR, 1.0);
    UV = p * 0.5 + 0.5;
}
