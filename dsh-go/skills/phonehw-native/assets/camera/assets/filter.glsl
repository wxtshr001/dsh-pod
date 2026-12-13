vec3 phonehwFilter(vec3 rgb, vec2 uv, float amount, int mode) {
    rgb = clamp(rgb, 0.0, 1.0);
    amount = clamp(amount, 0.0, 1.0);
    if (mode == 0 || amount <= 0.0) return rgb;

    float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
    vec3 graded = rgb;

    if (mode == 1) {
        float toe = 1.0 - smoothstep(0.08, 0.72, luma);
        vec3 warm = rgb + vec3(0.070, 0.024, -0.026) * toe
                        + vec3(0.025, 0.018, -0.008) * luma;
        float warmLuma = dot(warm, vec3(0.2126, 0.7152, 0.0722));
        warm = mix(vec3(warmLuma), warm, 0.92);
        warm = (warm - vec3(0.5)) * 1.07 + vec3(0.51, 0.50, 0.48);
        vec2 centered = uv * 2.0 - 1.0;
        float vignette = 1.0 - clamp(dot(centered, centered) * 0.075, 0.0, 0.12);
        graded = warm * vignette;
    } else if (mode == 2) {
        float shadow = 1.0 - smoothstep(0.12, 0.78, luma);
        float highlight = smoothstep(0.22, 0.92, luma);
        vec3 cinematic = rgb + vec3(-0.035, 0.022, 0.050) * shadow
                             + vec3(0.095, 0.026, -0.052) * highlight;
        float cinemaLuma = dot(cinematic, vec3(0.2126, 0.7152, 0.0722));
        cinematic = mix(vec3(cinemaLuma), cinematic, 1.08);
        graded = (cinematic - vec3(0.5)) * 1.055 + vec3(0.50, 0.50, 0.49);
    } else if (mode == 3) {
        // A mild S-curve keeps shadow and highlight detail at full strength.
        float mono = mix(luma, smoothstep(0.0, 1.0, luma), 0.32);
        // Bounded grain: dot < 76, with no large trig arguments on mediump.
        vec2 cell = floor(uv * 1024.0);
        float grain = fract(52.982 * fract(dot(cell, vec2(0.06711056, 0.00583715))));
        mono += (grain - 0.5) * 0.026 * smoothstep(0.0, 0.08, min(luma, 1.0 - luma));
        graded = vec3(mono);
    }

    return clamp(mix(rgb, graded, amount), 0.0, 1.0);
}
