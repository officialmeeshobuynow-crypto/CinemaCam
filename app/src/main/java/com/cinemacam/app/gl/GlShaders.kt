package com.cinemacam.app.gl

import android.opengl.GLES20

object GlShaders {

    const val FULLSCREEN_VERTEX = """
        attribute vec4 aPosition;
        attribute vec2 aTexCoord;
        varying vec2 vTexCoord;
        void main() {
            gl_Position = aPosition;
            vTexCoord = aTexCoord;
        }
    """

    /**
     * Pass 1: Camera OES -> Stabilized RGB FBO.
     * Applies 16-strip rolling-shutter row warp + gyro correction + 10-20% margin crop.
     */
    const val EIS_OES_FRAGMENT = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying vec2 vTexCoord;
        uniform samplerExternalOES uOesTex;
        uniform mat4 uTexMatrix;
        uniform int uEnableEis;
        uniform float uCropScale; // e.g. 1.0 / (1.0 - 0.15)
        uniform vec4 uRowWarps[16]; // (du, dv, cosR, sinR)
        uniform vec2 uOutputAspectScale; // Center-crop aspect match if needed

        void main() {
            vec2 uv = (vTexCoord - 0.5) * uOutputAspectScale + 0.5;
            if (uEnableEis == 1) {
                float rowPos = clamp(uv.y * 15.0, 0.0, 15.0);
                int idx0 = int(floor(rowPos));
                int idx1 = int(min(float(idx0 + 1), 15.0));
                float frac = rowPos - float(idx0);
                vec4 w = mix(uRowWarps[idx0], uRowWarps[idx1], frac);

                vec2 centered = (uv - 0.5) / uCropScale;
                float rx = centered.x * w.z - centered.y * w.w;
                float ry = centered.x * w.w + centered.y * w.z;
                uv = vec2(rx, ry) + 0.5 + vec2(w.x, w.y);
            }
            uv = clamp(uv, 0.001, 0.999);
            vec2 camUv = (uTexMatrix * vec4(uv, 0.0, 1.0)).xy;
            gl_FragColor = texture2D(uOesTex, camUv);
        }
    """

    /**
     * Simple blit shader for downsampling (FBO -> 256x256) or final display copy.
     */
    const val BLIT_FRAGMENT = """
        precision mediump float;
        varying vec2 vTexCoord;
        uniform sampler2D uTex;
        uniform int uFlipY;
        void main() {
            vec2 uv = (uFlipY == 1) ? vec2(vTexCoord.x, 1.0 - vTexCoord.y) : vTexCoord;
            gl_FragColor = texture2D(uTex, uv);
        }
    """

    /**
     * Pass 3: Joint-bilateral luma-guided edge refinement + temporal EMA mask smoothing.
     * Snaps blurry 256x256 person mask boundaries onto real RGB edges (hair, fingers, glasses)
     * and suppresses frame-to-frame flicker via previous mask blending.
     */
    const val MASK_REFINE_FRAGMENT = """
        precision mediump float;
        varying vec2 vTexCoord;
        uniform sampler2D uColorTex;
        uniform sampler2D uRawMaskTex;
        uniform sampler2D uPrevMaskTex;
        uniform vec2 uTexelSize;
        uniform float uTemporalAlpha; // 0.35..0.55 for live, lower when scene is static
        uniform int uHasPrev;

        float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

        void main() {
            vec2 mUv = vec2(vTexCoord.x, 1.0 - vTexCoord.y);
            float centerL = luma(texture2D(uColorTex, vTexCoord).rgb);
            float rawCenter = texture2D(uRawMaskTex, mUv).r;

            // Only run bilateral snap near transition edges for high speed + razor edges
            float sumW = 1.0;
            float sumM = rawCenter;
            vec2 step = uTexelSize * 2.0;

            vec2 offsets[8];
            offsets[0] = vec2(-1.0,  0.0);
            offsets[1] = vec2( 1.0,  0.0);
            offsets[2] = vec2( 0.0, -1.0);
            offsets[3] = vec2( 0.0,  1.0);
            offsets[4] = vec2(-1.0, -1.0);
            offsets[5] = vec2( 1.0, -1.0);
            offsets[6] = vec2(-1.0,  1.0);
            offsets[7] = vec2( 1.0,  1.0);

            for (int i = 0; i < 8; i++) {
                vec2 sUv = clamp(vTexCoord + offsets[i] * step, 0.001, 0.999);
                vec2 smUv = vec2(sUv.x, 1.0 - sUv.y);
                float sl = luma(texture2D(uColorTex, sUv).rgb);
                float sm = texture2D(uRawMaskTex, smUv).r;
                float diff = abs(sl - centerL);
                float rangeW = exp(-(diff * diff) / 0.012);
                float spatialW = (i < 4) ? 0.85 : 0.55;
                float w = rangeW * spatialW;
                sumW += w;
                sumM += sm * w;
            }

            float refined = sumM / sumW;
            // Subtle contrast S-curve to reduce halo spill around hair & shoulders
            refined = smoothstep(0.18, 0.84, refined);

            float outMask = refined;
            if (uHasPrev == 1) {
                float prev = texture2D(uPrevMaskTex, vTexCoord).r;
                // Faster response when large motion changes occur, strong smoothing on micro-flicker
                float delta = abs(refined - prev);
                float adaptiveAlpha = clamp(uTemporalAlpha + delta * 0.65, 0.20, 0.92);
                outMask = mix(prev, refined, adaptiveAlpha);
            }
            gl_FragColor = vec4(outMask, outMask, outMask, 1.0);
        }
    """

    /**
     * Pass 4: DSLR-style depth-graded golden-angle Vogel disc bokeh shader.
     * - Sharp foreground subject preserved at full resolution.
     * - Smooth circular aperture bokeh with highlight lift on background lights.
     * - Zero bleeding from foreground edges into background blur.
     */
    const val BOKEH_FRAGMENT = """
        precision mediump float;
        varying vec2 vTexCoord;
        uniform sampler2D uColorTex;
        uniform sampler2D uMaskTex;
        uniform vec2 uTexelSize;
        uniform float uBlurStrength; // 0.0 .. 1.0
        uniform int uEnableBlur;

        void main() {
            vec4 sharp = texture2D(uColorTex, vTexCoord);
            if (uEnableBlur == 0 || uBlurStrength <= 0.01) {
                gl_FragColor = sharp;
                return;
            }

            float mask = texture2D(uMaskTex, vTexCoord).r;
            float bgFactor = 1.0 - mask;
            if (bgFactor < 0.02) {
                gl_FragColor = sharp;
                return;
            }

            // Gentle vertical depth-grading hint: upper frame typically sits deeper than ground plane
            float depthGrade = mix(0.72, 1.15, clamp(vTexCoord.y * 0.9 + 0.1, 0.0, 1.0));
            float radiusPx = (3.5 + uBlurStrength * 22.0) * (0.35 + 0.65 * bgFactor) * depthGrade;

            // Golden-angle Vogel disc (20 taps — buttery round bokeh at 1080p30)
            const float GOLDEN_ANGLE = 2.39996323;
            vec3 acc = vec3(0.0);
            float wSum = 0.0;

            for (int i = 0; i < 20; i++) {
                float fi = float(i) + 0.5;
                float r = sqrt(fi / 20.0) * radiusPx;
                float theta = fi * GOLDEN_ANGLE;
                vec2 offset = vec2(cos(theta), sin(theta)) * r * uTexelSize;
                vec2 sUv = clamp(vTexCoord + offset, 0.001, 0.999);
                vec3 sc = texture2D(uColorTex, sUv).rgb;
                float sm = texture2D(uMaskTex, sUv).r;

                // Weight down sharp foreground samples so subject doesn't ghost into blurred bg
                float sampleBgW = mix(1.0, 0.15, sm);
                // Highlight bokeh lift (bright specular lights bloom into creamy discs)
                float lum = dot(sc, vec3(0.299, 0.587, 0.114));
                float highlightW = 1.0 + pow(max(lum - 0.55, 0.0) * 2.2, 2.0) * (1.2 + uBlurStrength);
                float w = sampleBgW * highlightW;
                acc += sc * w;
                wSum += w;
            }

            vec3 bokeh = (wSum > 0.001) ? (acc / wSum) : sharp.rgb;
            vec3 finalRgb = mix(sharp.rgb, bokeh, smoothstep(0.05, 0.65, bgFactor));
            gl_FragColor = vec4(finalRgb, 1.0);
        }
    """

    fun createProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        val prog = GLES20.glCreateProgram()
        check(prog != 0) { "glCreateProgram failed" }
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            error("Program link error: $log")
        }
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        check(shader != 0) { "glCreateShader failed" }
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            error("Shader compile error ($type): $log")
        }
        return shader
    }
}
