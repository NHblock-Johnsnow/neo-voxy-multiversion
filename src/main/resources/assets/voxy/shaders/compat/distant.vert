#version 460 core

//Distant contraption/track mesh: fully self-contained vertex path, no vanilla vertex formats or
//RenderTypes involved anywhere in the chain.

layout(location = 0) in vec3 aPos;
layout(location = 1) in vec2 aUv;
layout(location = 2) in vec2 aLightUv;
layout(location = 3) in float aShade;
layout(location = 4) in uint aFace;
//Tint (biome grass/foliage colour etc.), white for untinted geometry
layout(location = 5) in vec4 aColor;
layout(location = 6) in uint aCustomId;
#ifdef TILED_ATLAS
layout(std430, binding = 1) readonly buffer TiledSpriteTable {
    vec4 uSpriteRects[];
};
#endif
#if !defined(UNIFORM_LIGHT) && !defined(TRAIN_DEPTH_REPLAY) && !defined(TRANSLUCENT)
#define STATIC_BATCH
layout(location = 7) in vec3 aOrigin;
layout(location = 24) uniform mat4 uRotorTransforms[32];
#endif

//Full transform: (pipeline MVP or vanilla proj*view) * model
layout(location = 0) uniform mat4 uTransform;
layout(location = 6) uniform vec3 uMeshLod;
// 开启世界曲率时，uTransform 仅传相机相对模型矩阵，再按地形同款曲率弯曲后由 uViewProj 投影。
layout(location = 16) uniform mat4 uViewProj;
layout(location = 20) uniform vec3 uWorldCurve;
#ifdef UNIFORM_LIGHT
//Moving meshes bake without light; one light level per draw
layout(location = 4) uniform vec2 uLightUv;
//Baked faces are assembly-local; a rotated carriage/bogey needs them re-aimed or shader packs
//light (and specular-flare) the wrong side. Quarter turns about +Y, nearest-90 of the model yaw.
layout(location = 5) uniform uint uFaceRotY;
//+90 deg about +Y: NORTH->WEST, SOUTH->EAST, WEST->SOUTH, EAST->NORTH (indexed by face-2)
const uint FACE_ROT_Y[4] = uint[4](4u, 5u, 3u, 2u);
#endif

layout(location = 0) out vec2 fUv;
layout(location = 1) out vec2 fLightUv;
layout(location = 2) out float fShade;
layout(location = 3) flat out uint fFace;
layout(location = 4) out vec4 fColor;
layout(location = 5) flat out uint fCustomId;
#ifdef TILED_ATLAS
layout(location = 6) flat out vec4 fSpriteRect;
layout(location = 7) flat out float fSpriteMaxMip;
#endif

#ifdef TRAIN_DEPTH_REPLAY
layout(location = 8) uniform mat4 uLodTransform;
layout(location = 6) out vec4 fLodClip;
#endif

#if defined(PATCHED_SHADER) || defined(TRAIN_DEPTH_REPLAY)
vec2 distantTaaShift();
#endif

vec3 applyWorldCurvature(vec3 relPos) {
    float radius = uWorldCurve.x;
    float distanceFromCamera = length(relPos.xz);
    float curvedDistance = distanceFromCamera - uWorldCurve.y;
    if (radius <= 0.0 || curvedDistance <= 0.0) return relPos;
    float localRadius = max(radius + relPos.y + uWorldCurve.z, 1.0);
    float angle = curvedDistance / localRadius;
    relPos.y += (cos(angle) - 1.0) * localRadius;
    relPos.xz *= (uWorldCurve.y + sin(angle) * localRadius) / distanceFromCamera;
    return relPos;
}

void main() {
    // 批量绘制的顶点已经按层级烘焙，负值标记独立的实例平移。
    vec3 position = aPos;
    #ifdef STATIC_BATCH
    if (uMeshLod.z == -1.0) position += aOrigin;
    #endif
    if (uMeshLod.x > 0.0) position = floor(aPos / uMeshLod.x) * uMeshLod.x;
    if (uMeshLod.z > 0.0) {
        vec3 coarse = floor(aPos / uMeshLod.y) * uMeshLod.y;
        position = mix(position, coarse, uMeshLod.z);
    }
    if (uWorldCurve.x > 0.0) {
        vec3 curved = applyWorldCurvature((uTransform * vec4(position, 1.0)).xyz);
        gl_Position = uViewProj * vec4(curved, 1.0);
        #ifdef TRAIN_DEPTH_REPLAY
        fLodClip = uLodTransform * vec4(curved, 1.0);
        fLodClip.xy += distantTaaShift() * fLodClip.w;
        #endif
    } else {
        #ifdef STATIC_BATCH
        if (uMeshLod.z == -2.0) gl_Position = uRotorTransforms[gl_InstanceID] * vec4(position, 1.0);
        else
        #endif
        gl_Position = uTransform * vec4(position, 1.0);
        #ifdef TRAIN_DEPTH_REPLAY
        // 回写沿用原版投影，LOD 遮挡采样则匹配光影抖动。
        fLodClip = uLodTransform * vec4(position, 1.0);
        fLodClip.xy += distantTaaShift() * fLodClip.w;
        #endif
    }
    #ifdef PATCHED_SHADER
    gl_Position.xy += distantTaaShift() * gl_Position.w;
    #endif
    #ifdef TILED_ATLAS
    uint spriteId = uint(aUv.x + 0.5);
    uint spriteFlags = uint(aUv.y + 0.5);
    uint orient = spriteFlags & 7u;
    fSpriteRect = uSpriteRects[spriteId];
    fSpriteMaxMip = float(spriteFlags >> 3u);
    vec2 tileUv = (aFace < 2u) ? aPos.xz : (aFace < 4u ? aPos.xy : aPos.zy);
    if ((orient & 1u) != 0u) tileUv = tileUv.yx;
    if ((orient & 2u) != 0u) tileUv.x = -tileUv.x;
    if ((orient & 4u) != 0u) tileUv.y = -tileUv.y;
    fUv = tileUv;
    #else
    fUv = aUv;
    #endif
    fColor = aColor;
    fCustomId = aCustomId;
    #ifdef UNIFORM_LIGHT
    fLightUv = uLightUv;
    uint face = aFace;
    float shade = aShade;
    for (uint i = 0u; i < uFaceRotY; i++) {
        if (face >= 2u) {
            face = FACE_ROT_Y[face - 2u];
        }
    }
    if (uFaceRotY != 0u && face >= 2u) {
        //Horizontal shade follows the re-aimed face (vanilla: N/S 0.8, W/E 0.6)
        shade = face <= 3u ? 0.8 : 0.6;
    }
    fShade = shade;
    fFace = face;
    #else
    fLightUv = aLightUv;
    fShade = aShade;
    fFace = aFace;
    #endif
}
