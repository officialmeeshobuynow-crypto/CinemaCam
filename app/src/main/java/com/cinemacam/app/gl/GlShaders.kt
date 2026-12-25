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
     * Uses GLSL ES 1.00-safe weighted loop (no dynamic uniform array indexing!) so it compiles
     * reliably on ALL Adreno, Mali, PowerVR, and Mediatek GPUs.
     */
    const val EIS_OES_FRAGMENT = """
        #extension GL_OES_EGL_image_external : require
        precision mediump float;
        varying vec2 vTexCoord;
        uniform samplerExternalOES uOesTex;
        uniform mat4 uTexMatrix;
        uniform int uEnableEis;
        uniform float uCropScale;
        uniform vec4 uRowWarps[16];
        uniform vec2 uOutputAspectScale;

        void main() {
            vec2 uv = (vTexCoord - 0.5) * uOutputAspectScale + 0.5;
            if (uEnableEis == 1) {
                float rowPos = clamp(uv.y * 15.0, 0.0, 15.0);
                vec4 w = vec4(0.0);
                float wTotal = 0.0;
                for (int i = 0; i < 16; i++) {
                    float wt = max(0.0, 1.0 - abs(rowPos - float(i)));
                    w += uRowWarps[i] * wt;
                    wTotal += wt;
                }
                if (wTotal > 0.001) w /= wTotal;

                vec2 centered = (uv - 0.5) / max(uCropScale, 1.0);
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
     * Aspect-ratio-aware blit shader for downsampling (256x256) or center-cropped display copy.
     */
    const val BLIT_FRAGMENT = """
        precision mediump float;
        varying vec2 vTexCoord;
        uniform sampler2D uTex;
        uniform int uFlipY;
        uniform vec2 uScale;
        void main() {
            vec2 uv = (vTexCoord - 0.5) * uScale + 0.5;
            if (uFlipY == 1) uv.y = 1.0 - uv.y;
            uv = clamp(uv, 0.001, 0.999);
            gl_FragColor = texture2D(uTex, uv);
        }
    """

    /**
     * Pass 3: Joint-bilateral luma-guided edge refinement + temporal EMA mask smoothing.
     * Fully unrolled (zero dynamic local array indexing) for strict Mali/PowerVR GLSL ES 1.00 drivers.
     */
    const val MASK_REFINE_FRAGMENT = """
        precision mediump float;
        varying vec2 vTexCoord;
        uniform sampler2D uColorTex;
        uniform sampler2D uRawMaskTex;
        uniform sampler2D uPrevMaskTex;
        uniform vec2 uTexelSize;
        uniform float uTemporalAlpha;
        uniform int uHasPrev;

        float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

        vec2 bilatTap(vec2 offset, float spatialW, float centerL) {
            vec2 sUv = clamp(vTexCoord + offset, 0.001, 0.999);
            vec2 smUv = vec2(sUv.x, 1.0 - sUv.y);
            float sl = luma(texture2D(uColorTex, sUv).rgb);
            float sm = texture2D(uRawMaskTex, smUv).r;
            float diff = abs(sl - centerL);
            float rangeW = exp(-(diff * diff) / 0.012);
            float w = rangeW * spatialW;
            return vec2(sm * w, w);
        }

        void main() {
            vec2 mUv = vec2(vTexCoord.x, 1.0 - vTexCoord.y);
            float centerL = luma(texture2D(uColorTex, vTexCoord).rgb);
            float rawCenter = texture2D(uRawMaskTex, mUv).r;

            vec2 step = uTexelSize * 2.0;
            float sumM = rawCenter;
            float sumW = 1.0;

            vec2 t;
            t = bilatTap(vec2(-step.x, 0.0), 0.85, centerL); sumM += t.x; sumW += t.y;
            t = bilatTap(vec2( step.x, 0.0), 0.85, centerL); sumM += t.x; sumW += t.y;
            t = bilatTap(vec2(0.0, -step.y), 0.85, centerL); sumM += t.x; sumW += t.y;
            t = bilatTap(vec2(0.0,  step.y), 0.85, centerL); sumM += t.x; sumW += t.y;
            t = bilatTap(vec2(-step.x, -step.y), 0.55, centerL); sumM += t.x; sumW += t.y;
            t = bilatTap(vec2( step.x, -step.y), 0.55, centerL); sumM += t.x; sumW += t.y;
            t = bilatTap(vec2(-step.x,  step.y), 0.55, centerL); sumM += t.x; sumW += t.y;
            t = bilatTap(vec2( step.x,  step.y), 0.55, centerL); sumM += t.x; sumW += t.y;

            float refined = smoothstep(0.18, 0.84, sumM / sumW);
            float outMask = refined;
            if (uHasPrev == 1) {
                float prev = texture2D(uPrevMaskTex, vTexCoord).r;
                float delta = abs(refined - prev);
                float adaptiveAlpha = clamp(uTemporalAlpha + delta * 0.65, 0.20, 0.92);
                outMask = mix(prev, refined, adaptiveAlpha);
            }
            gl_FragColor = vec4(outMask, outMask, outMask, 1.0);
        }
    """

    /**
     * Pass 4: DSLR-style depth-graded golden-angle Vogel disc bokeh shader.
     */
    const val BOKEH_FRAGMENT = """
        precision mediump float;
        varying vec2 vTexCoord;
        uniform sampler2D uColorTex;
        uniform sampler2D uMaskTex;
        uniform vec2 uTexelSize;
        uniform float uBlurStrength;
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

            float depthGrade = mix(0.72, 1.15, clamp(vTexCoord.y * 0.9 + 0.1, 0.0, 1.0));
            float radiusPx = (3.5 + uBlurStrength * 22.0) * (0.35 + 0.65 * bgFactor) * depthGrade;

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

                float sampleBgW = mix(1.0, 0.15, sm);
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
