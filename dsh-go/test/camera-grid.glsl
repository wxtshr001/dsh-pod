// Diagnostic only. Use a 1280x720 stream and a nonzero mode. Draw in raw
// buffer coordinates so a wrong camera transform will also distort the grid.
vec3 phonehwFilter(vec3 rgb, vec2 uv, float amount, int mode) {
    vec2 p = (vSourceUv - vec2(.5)) * vec2(1280., 720.);
    vec2 grid = abs(mod(p + vec2(40.), vec2(80.)) - 40.);
    if (abs(length(p) - 160.) < 3.) return vec3(1., .1, .1);
    if (min(grid.x, grid.y) < 1.5) return vec3(.4, .85, .9);
    return vec3(.02, .075, .16);
}
