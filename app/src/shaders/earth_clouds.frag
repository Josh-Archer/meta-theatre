#version 450
#extension GL_ARB_separate_shader_objects : enable
#extension GL_ARB_shading_language_420pack : enable
#include "earth_fragment.glsl"
layout(set = 3, binding = 1) uniform sampler2D cloudMap;

vec2 densityGradient(vec2 stepSize) {
    return vec2(
        texture(cloudMap, earth.uv - vec2(stepSize.x, 0.0)).a - texture(cloudMap, earth.uv + vec2(stepSize.x, 0.0)).a,
        texture(cloudMap, earth.uv - vec2(0.0, stepSize.y)).a - texture(cloudMap, earth.uv + vec2(0.0, stepSize.y)).a);
}

void main() {
    vec4 cloud = texture(cloudMap, earth.uv);
    float density = cloud.a;
    vec3 profile = cloudProfile(cloud);
    // Resolve filaments and broad billows separately. A single one-texel slope
    // becomes almost flat when viewed through lower mip levels from orbit.
    vec2 detailStep = max(2.0 / vec2(textureSize(cloudMap, 0)), fwidth(earth.uv));
    vec3 normal = normalize(earth.localNormal);
    mat3 frame = earthTangentFrame(normal);
    vec2 gradient = densityGradient(detailStep) * 1.35 + densityGradient(detailStep * 4.0) * 0.55;
    vec3 billow = normalize(frame * normalize(vec3(gradient * (1.3 + profile.x * 2.2), 1.0)));
    vec3 sun = localSun();
    float elevation = dot(normal, sun);
    // Higher decks still catch the sun beyond the surface terminator.
    float sunset = elevation + 0.018 + 0.047 * profile.x;
    float daylight = dayWeight(sunset);
    vec2 offset = cloudSunOffset(sun, frame, elevation) * (0.4 + profile.x);
    float ahead = texture(cloudMap, earth.uv + offset * 0.45).a;
    float farAhead = texture(cloudMap, earth.uv + offset).a;
    float selfShadow = exp(-(max(ahead - density, 0.0) * 2.0 + max(farAhead - density, 0.0) * 1.5));
    float direct = max(dot(billow, sun), 0.0) * selfShadow;
    float multipleScattering = 0.18 + 0.16 * (1.0 - exp(-density * 2.0));
    // Low-angle sunlight crosses more air. Keep the indirect light cool
    // while exposed cloud tops warm and the shadowed sides turn blue.
    float lowSun = 1.0 - smoothstep(-0.045, 0.25, sunset);
    vec3 sunlight = mix(vec3(1.0), vec3(1.0, 0.43, 0.18), lowSun);
    vec3 diffuseSky = vec3(0.55, 0.70, 0.96) * multipleScattering * (1.0 - 0.70 * lowSun);
    vec3 color = vec3(0.0012, 0.0018, 0.0032)
        + daylight * (diffuseSky + sunlight * (0.84 * direct + 0.065));
    // Forward scattering at thin edges gives sunlit cirrus and storm anvils a soft silver lining.
    float forwardScatter = pow(max(dot(localView(), -sun), 0.0), 12.0);
    color += vec3(0.55, 0.62, 0.72) * forwardScatter * (1.0 - density) * daylight * (0.25 + profile.y * 0.3);
    color += vec3(0.12, 0.033, 0.007) * exp(-abs(sunset) * 26.0) * selfShadow;
    float opticalOpacity = (1.0 - exp(-density * (2.4 + profile.y * 0.9))) * 0.96;
    outColor = vec4(color, opticalOpacity);
}
