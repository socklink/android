package sols.sync.agent.live

/**
 * Draws the gel: a soft body with light bent through it, on a transparent page. Written in AGSL,
 * which needs Android 13; the uniforms come from [GelBody].
 *
 * The body is a distance field, so parts melt into each other. Its slope gives the surface a
 * thickness, and that gives the shine, the bright rim and the colours that drift inside.
 */
internal const val GEL_SHADER = """
uniform float2 view;
uniform float2 center;
uniform float radius;
uniform float3 deep;
uniform float3 main_;
uniform float3 bright;
uniform float flow;
uniform float spin;
uniform float level;
uniform float wobble;
uniform float split;
uniform float square;
uniform float stretch;
uniform float sag;
uniform float rings;
uniform float glow;
uniform float3 drop;
uniform float3 poke;
uniform float wave;

float melt(float a, float b, float k) {
    float h = max(k - abs(a - b), 0.0) / k;
    return min(a, b) - h * h * k * 0.25;
}

float body(float2 p) {
    float2 q = float2(p.x / (1.0 + stretch), p.y * (1.0 + stretch * 0.7));
    // A sagging body is flat below, like a drop on a table.
    q.y = q.y - sag * 0.32;
    q.y = q.y * (1.0 + sag * 0.55 * step(0.0, q.y));
    float far = length(q);
    float2 a = abs(q) + 0.0001;
    float boxy = pow(a.x * a.x * a.x * a.x + a.y * a.y * a.y * a.y, 0.25);
    float d = mix(far, boxy * 1.08, square) - (1.0 - 0.42 * split);
    if (split > 0.01) {
        for (int i = 0; i < 3; i++) {
            float turn = spin + float(i) * 2.0944;
            float out_ = split * (0.60 + 0.12 * sin(spin * 1.7 + float(i) * 2.0));
            float2 at = float2(cos(turn), sin(turn)) * out_;
            d = melt(d, length(q - at) - 0.40 * split - 0.04 * float(i) * split, 0.42);
        }
    }
    if (drop.z > 0.01) {
        d = melt(d, length(p - drop.xy) - drop.z, 0.46);
    }
    float edge = smoothstep(0.25, 1.0, far);
    float roll = sin(q.x * 2.3 + flow) + sin(q.y * 2.9 - flow * 1.3) + sin((q.x + q.y) * 1.9 + flow * 0.7);
    float turn = atan(q.y, q.x);
    // Heard sound ripples around the rim; its own voice runs along it, like a string.
    float heard = sin(turn * 6.0 + flow * 2.6) * 0.55 + sin(turn * 9.0 - flow * 3.4) * 0.45;
    float said = sin(q.x * 5.2 - flow * 5.0) * sign(q.y) * smoothstep(1.05, 0.2, abs(q.x)) * smoothstep(0.0, 0.5, abs(q.y));
    d += roll * wobble * 0.33 + mix(heard * 0.055, said * 0.095, smoothstep(-0.6, 0.6, rings)) * level * edge;
    float2 to = p - poke.xy;
    return d + poke.z * 0.42 * exp(-dot(to, to) * 3.5);
}

float drift(float2 p) {
    p += 0.55 * float2(sin(p.y * 2.1 + flow * 0.9), cos(p.x * 1.8 - flow * 0.7));
    p += 0.35 * float2(sin(p.y * 3.7 - flow * 1.1), cos(p.x * 3.1 + flow * 0.8));
    return 0.5 + 0.5 * sin(p.x * 1.5 + p.y * 1.1 + flow * 0.4);
}

half4 main(float2 at) {
    float2 p = (at - center) / radius;
    float d = body(p);
    float pixel = 1.5 / radius;

    // Light around the body. It ends before the view does.
    float2 border = min(at, view - at) / radius;
    float window = smoothstep(0.0, 1.0, min(min(border.x, border.y), 1.62 - length(p) + 0.9));
    float away = max(d, 0.0);
    float halo = (exp(-away * 3.2) * 0.34 + exp(-away * 11.0) * 0.30) * glow;
    float ripple = sin((away * 13.0 - flow * 2.4 * sign(rings)));
    halo += smoothstep(0.55, 1.0, ripple) * exp(-away * 3.6) * abs(rings) * (0.10 + 0.55 * level);
    float ring = (away - wave * 0.9) * 16.0;
    halo += exp(-ring * ring) * (1.0 - wave) * step(0.001, wave) * 0.75;
    halo *= window;
    float3 color = mix(main_, bright, 0.15) * halo;
    float alpha = clamp(halo, 0.0, 1.0);

    float inside = smoothstep(pixel, -pixel, d);
    if (inside > 0.0) {
        float e = 0.02;
        float2 slope = float2(body(p + float2(e, 0.0)) - d, body(p + float2(0.0, e)) - d) / e;
        float t = clamp(-d / 0.78, 0.0, 1.0);
        float up = sqrt(max(1.0 - (1.0 - t) * (1.0 - t), 0.0));
        float3 n = normalize(float3(slope * (1.0 - up) * 1.25, up + 0.06));

        // Looking through the gel bends what is inside.
        float2 through = p - n.xy * 0.42;
        float a = drift(through * 0.85);
        float b = drift(through.yx * 0.95 + 4.0);
        float3 gel = mix(deep, main_, smoothstep(0.0, 0.85, a));
        gel = mix(gel, bright, smoothstep(0.35, 1.05, b) * (0.34 + 0.35 * level));
        // Thin at the rim, dense in the middle; light from above gathers on the far side.
        float gather = smoothstep(-0.25, 0.95, dot(n.xy, float2(0.42, 0.90)));
        gel *= 0.46 + 0.42 * up;
        gel += main_ * gather * 0.55 + bright * gather * gather * 0.42;
        float rim = pow(1.0 - n.z, 2.6);
        gel += mix(main_, bright, 0.65) * rim * 0.80;
        gel += bright * exp(-dot(through, through) * 5.0) * (0.10 + 0.55 * level);

        // Little bubbles, caught in the gel.
        for (int i = 0; i < 4; i++) {
            float k = float(i);
            float2 spot = float2(sin(flow * 0.23 + k * 2.4) * 0.52, cos(flow * 0.19 + k * 1.7) * 0.50);
            float size = 0.030 + 0.014 * k;
            float gap = length(p - n.xy * 0.06 - spot * (1.0 - 0.35 * split)) / size;
            float shell = smoothstep(1.0, 0.86, gap) * smoothstep(0.35, 1.0, gap);
            gel += bright * shell * 0.32 * smoothstep(0.55, 0.9, up);
        }

        // A window's reflection, a small sharp one, and a soft sheen.
        float3 light = normalize(float3(-0.50, -0.72, 0.62));
        float shine = max(dot(n, light), 0.0);
        gel += float3(1.0) * (smoothstep(0.955, 0.992, shine) * 0.78 + pow(shine, 7.0) * 0.20);
        float spark = max(dot(n, normalize(float3(0.62, 0.52, 0.60))), 0.0);
        gel += bright * smoothstep(0.985, 0.998, spark) * 0.55;

        gel = gel / (1.0 + max(max(gel.r, max(gel.g, gel.b)) - 0.92, 0.0));
        color = mix(color, clamp(gel, 0.0, 1.0), inside);
        alpha = mix(alpha, 1.0, inside);
    }
    // Hides steps in the glow on a black page.
    float grain = fract(sin(dot(at, float2(12.9898, 78.233))) * 43758.5453) - 0.5;
    color = max(color + grain / 255.0 * step(0.004, alpha), 0.0);
    return half4(half3(min(color, float3(max(alpha, 0.0)))), half(alpha));
}
"""
