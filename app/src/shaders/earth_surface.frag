#version 450
#extension GL_ARB_separate_shader_objects : enable
#extension GL_ARB_shading_language_420pack : enable
#include "earth_fragment.glsl"

layout(set = 3, binding = 1) uniform sampler2D dayMap;
layout(set = 3, binding = 2) uniform sampler2D nightMap;
layout(set = 3, binding = 3) uniform sampler2D normalMap;
layout(set = 3, binding = 4) uniform sampler2D oceanMap;
layout(set = 3, binding = 5) uniform sampler2D cloudMap;

vec3 terrainNormal(mat3 frame) {
    vec3 bump = decodeData(texture(normalMap, earth.uv).xyz) * 2.0 - 1.0;
    // Authored OpenGL normal's +Y points north, while glTF's increasing V points south.
    bump.y = -bump.y;
    bump.xy *= 0.28;
    return normalize(frame * normalize(bump));
}

void main() {
    vec3 normal = normalize(earth.localNormal);
    vec3 sun = localSun();
    float elevation = dot(normal, sun);
    float daylight = dayWeight(elevation);
    mat3 frame = earthTangentFrame(normal);
    vec3 bumpNormal = terrainNormal(frame);
    vec4 cloud = texture(cloudMap, earth.uv);
    vec2 shadowOffset = cloudSunOffset(sun, frame, elevation) * (0.4 + cloudProfile(cloud).x);
    float cloudDensity = texture(cloudMap, earth.uv + shadowOffset).a;
    float softDensity = texture(cloudMap, earth.uv + shadowOffset * 0.7).a;
    float cloudTransmission = exp(-(cloudDensity + softDensity) * 0.7);
    float diffuse = 0.065 + 0.935 * max(dot(bumpNormal, sun), 0.0) * cloudTransmission;
    vec3 day = texture(dayMap, earth.uv).rgb;
    vec3 city = texture(nightMap, earth.uv).rgb;
    float darkness = 1.0 - smoothstep(-0.18, -0.025, elevation);
    // Roll off the brightest city centres without clipping their warm colour.
    float peak = max(max(city.r, city.g), city.b);
    vec3 lights = city * (2.7 / (1.0 + 1.8 * peak));
    vec3 sunlight = mix(vec3(1.0, 0.59, 0.32), vec3(1.0), smoothstep(0.0, 0.25, elevation));
    vec3 color = day * (0.004 + sunlight * daylight * diffuse)
        + lights * darkness * exp(-cloud.a * 1.3);
    vec3 view = localView();
    float grazing = 1.0 - clamp(dot(normal, view), 0.0, 1.0);
    float rim = grazing * grazing;
    vec3 halfVector = sun + view;
    // At midnight the two vectors can be opposite; prevent a zero normalization.
    if (dot(halfVector, halfVector) > 1e-6) {
        // Wind-roughened water spreads the solar reflection around a
        // narrower glint. Terrain normals must not imprint on open ocean.
        vec3 halfDir = normalize(halfVector);
        float slope = clamp(dot(normal, halfDir), 0.0, 1.0);
        float lobe = pow(slope, 64.0);
        float highlight = lobe * (0.34 + 0.66 * lobe * lobe * lobe);
        float angle = 1.0 - clamp(dot(view, halfDir), 0.0, 1.0);
        float a2 = angle * angle;
        float fresnel = 0.020 + 0.980 * a2 * a2 * angle;
        float ocean = linear_to_srgb(texture(oceanMap, earth.uv).r);
        color += sunlight * (6.0 * fresnel * ocean * highlight * daylight * cloudTransmission);
    }
    color = mix(color, vec3(0.12, 0.25, 0.48), rim * daylight * 0.065);
    color += vec3(0.075, 0.018, 0.004) * exp(-abs(elevation) * 22.0) * rim;
    // The SDK's render target expects linear output (same convention as stock PBR).
    outColor = vec4(color, 1.0);
}
