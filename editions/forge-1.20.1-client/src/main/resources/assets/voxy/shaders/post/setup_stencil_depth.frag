#version 450 core

layout(binding = 0) uniform sampler2D depthTex;
layout(location = 1) uniform vec2 scaleFactor;
layout(location = 2) uniform bool keepVanillaDepth;
layout(location = 3) uniform vec4 clipZ;
layout(location = 4) uniform vec4 clipW;

#import <voxy:util/depthutils.glsl>

in vec2 UV;

void main() {
    float vanillaDepth = texture(depthTex, UV * scaleFactor).r;
    if (abs(vanillaDepth - FAR) < 1e-5) discard;
    if (!keepVanillaDepth) {
        gl_FragDepth = NEAR;
        return;
    }
    vec4 clip = vec4(SCREEN2NDC(vec3(UV, vanillaDepth)), 1.0);
    gl_FragDepth = clamp(NDC2SCREEN_DEPTH(dot(clipZ, clip) / dot(clipW, clip)), 0.0, 1.0);
}
