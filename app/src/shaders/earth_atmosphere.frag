#version 450
#extension GL_ARB_separate_shader_objects : enable
#extension GL_ARB_shading_language_420pack : enable
#include "earth_fragment.glsl"

void main() {
    vec3 normal = normalize(earth.localNormal);
    vec3 sun = localSun();
    vec3 view = localView();
    float viewCos = clamp(dot(normal, view), 0.0, 1.0);
    // Trace to the surface or, off the limb, through both halves of the shell.
    // Calculate the chord directly to avoid subtracting two nearly equal radii.
    float radius = length(earth.localPosition);
    float outer = radius * viewCos;
    float impact2 = max(0.0, radius * radius - outer * outer);
    float inner = sqrt(max(0.0, 1.0 - impact2));
    float path = impact2 <= 1.0 ? outer - inner : 2.0 * outer;
    float altitude = max(0.0, sqrt(impact2) - 1.0);
    float depth = max(0.0, path) * exp(-altitude / 0.0021) * 4.6;

    // Use the illuminated air near the planet, not the displaced outer shell,
    // to locate dusk. This keeps the horizon in phase with the terrain.
    vec3 samplePoint = earth.localPosition - view * max(0.0, outer - inner);
    float elevation = dot(normalize(samplePoint), sun);
    float mu = clamp(dot(view, -sun), -1.0, 1.0);
    float rayleigh = 0.75 * (1.0 + mu * mu);
    float forward = pow(max(mu, 0.0), 8.0);
    float twilight = exp(-abs(elevation) * 17.0);
    vec3 sky = mix(vec3(0.045, 0.25, 0.70), vec3(0.68, 0.145, 0.028), twilight);
    vec3 color = sky * rayleigh + vec3(0.45, 0.32, 0.20) * forward;
    float light = smoothstep(-0.14, 0.12, elevation);
    float alpha = (1.0 - exp(-depth)) * (0.012 + 0.988 * light);
    outColor = vec4(color, alpha);
}
