/*
 *  Copyright (C) 2026 Team Kodi
 *  This file is part of Kodi - https://kodi.tv
 *
 *  SPDX-License-Identifier: GPL-2.0-or-later
 *  See LICENSES/README.md for more information.
 */

// Blends the GUI over the carrier frame in the source colour space.

Texture2D<float4> gFrame : register(t0);
Texture2D<float4> gGui : register(t1);
cbuffer Params : register(b0)
{
  float4 gToSource[3];
  float4 gToCodes[3];
  float4 gOffset;
  uint gW;
  uint gBits;
  uint gGuiW;
  uint gGuiH;
  float gPeak; // GUI white, 1 = 10000 cd/m²
  int gCursorX;
  int gCursorY;
  uint gCursorSize;
};

float3 SrgbToLinear(float3 c)
{
  return c <= 0.04045 ? c / 12.92 : pow((c + 0.055) / 1.055, 2.4);
}

float3 LinearToPq(float3 l)
{
  float3 p = pow(max(l, 0), 0.1593017578125);
  return pow((0.8359375 + 18.8515625 * p) / (1 + 18.6875 * p), 78.84375);
}

float LinearToPqScalar(float l)
{
  float p = pow(max(l, 0.0), 0.1593017578125);
  return pow((0.8359375 + 18.8515625 * p) / (1.0 + 18.6875 * p), 78.84375);
}

float PqToLinearScalar(float pq)
{
  float p = pow(max(pq, 0.0), 1.0 / 78.84375);
  return pow(max(p - 0.8359375, 0.0) / max(18.8515625 - 18.6875 * p, 1e-6), 1.0 / 0.1593017578125);
}

float3 Apply(float4 m[3], float3 v)
{
  return float3(dot(m[0].xyz, v), dot(m[1].xyz, v), dot(m[2].xyz, v));
}

// Analytical anti-aliased Windows-style arrow cursor rendered directly at live Win32 coordinates
// (zero Chromium/WGC pipeline lag, preserving row-0 RPU metadata parity).
float4 CursorSample(int x, int y)
{
  if (gCursorSize == 0)
    return 0;
  float s = (float)gCursorSize / 22.0;
  float2 q = (float2(x - gCursorX, y - gCursorY) + 0.5) / s;
  if (q.x < -2.0 || q.y < -2.0 || q.x > 15.0 || q.y > 23.0)
    return 0;

  static const float2 v[7] = {
    float2(0.0,  0.0),
    float2(0.0, 17.5),
    float2(4.2, 13.5),
    float2(7.2, 20.4),
    float2(9.8, 19.2),
    float2(6.8, 12.4),
    float2(12.6, 12.4)
  };
  float d = dot(q - v[0], q - v[0]);
  float signVal = 1.0;
  [unroll]
  for (int i = 0, j = 6; i < 7; j = i, i++)
  {
    float2 e = v[j] - v[i];
    float2 w = q - v[i];
    float2 b = w - e * clamp(dot(w, e) / dot(e, e), 0.0, 1.0);
    d = min(d, dot(b, b));
    bool c1 = q.y >= v[i].y;
    bool c2 = q.y < v[j].y;
    bool c3 = e.x * w.y > e.y * w.x;
    if ((c1 && c2 && c3) || (!c1 && !c2 && !c3))
      signVal = -signVal;
  }
  float sd = signVal * sqrt(d);
  float aa = max(0.55 / s, 0.25);
  float fillA = 1.0 - smoothstep(-aa, aa, sd);
  float outlineA = 1.0 - smoothstep(1.15 - aa, 1.15 + aa, sd);
  if (outlineA <= 0.001)
    return 0;
  return float4(fillA, fillA, fillA, outlineA);
}

// xyz: Y, Cb, Cr codes; w: alpha.
float4 GuiSample(int x, int y)
{
  float4 s = (x >= 0 && y >= 0 && x < (int)gGuiW && y < (int)gGuiH)
      ? gGui.Load(int3(x, y, 0))
      : float4(0, 0, 0, 0);
  float4 cur = CursorSample(x, y);
  if (cur.a > 0)
    s = float4(cur.rgb + s.rgb * (1.0 - cur.a), cur.a + s.a * (1.0 - cur.a));
  if (s.a <= 0)
    return 0;
  float3 lin = SrgbToLinear(saturate(s.rgb / s.a));
  float3 pq = LinearToPq(Apply(gToSource, lin) * gPeak);
  return float4(clamp(4096 * (Apply(gToCodes, pq) + gOffset.xyz), 0, 4095), s.a);
}

uint Parity(uint luma, uint chroma)
{
  return (countbits(luma) + countbits(chroma)) & 1;
}

float4 main(float4 pos : SV_Position) : SV_Target
{
  int2 p = int2(pos.xy);
  float4 frame = gFrame.Load(int3(p, 0));
  uint3 bytes = (uint3)round(frame.rgb * 255);
  uint luma = bytes.g * 16 + (bytes.b & 15);
  uint chroma = bytes.r * 16 + (bytes.b >> 4);
  uint bit = Parity(luma, chroma);

  int cx = p.x & ~1;
  float4 l = GuiSample(cx - 1, p.y);
  float4 m = GuiSample(cx, p.y);
  float4 r = GuiSample(cx + 1, p.y);
  bool odd = (p.x & 1) != 0;
  float4 cur = odd ? r : m;
  float coverage = 0.25 * l.w + 0.5 * m.w + 0.25 * r.w;
  if (cur.w == 0 && coverage == 0)
    return frame;

  // Blend luma in linear optical light (ST 2084 inverse -> Porter-Duff src-over -> ST 2084)
  // rather than interpolating PQ code values directly, which crushed semi-transparent dark
  // overlays (HUD vignettes/scrims) ~5x too dark and created a harsh shelf across alpha gradients.
  float yScale = gToCodes[0].x + gToCodes[0].y + gToCodes[0].z;
  float y;
  float cWeight = coverage;
  if (cur.w >= 0.999)
  {
    y = floor(cur.x + 0.5);
  }
  else if (cur.w <= 0.0)
  {
    y = (float)luma;
  }
  else if (yScale > 0.1)
  {
    float bgPq = saturate((luma / 4096.0 - gOffset.x) / yScale);
    float fgPq = saturate((cur.x / 4096.0 - gOffset.x) / yScale);
    float bgLin = PqToLinearScalar(bgPq);
    float fgLin = PqToLinearScalar(fgPq);
    float outLin = bgLin * (1.0 - cur.w) + fgLin * cur.w;
    float outPq = LinearToPqScalar(outLin);
    y = floor(4096.0 * (gOffset.x + yScale * outPq) + 0.5);
    // For pure-black darkening overlays (vignettes/scrims), attenuate chroma proportionally
    // to the PQ luma drop instead of desaturating by raw alpha so colours stay natural.
    if (fgPq < 1e-4 && bgPq > 1e-4)
      cWeight = saturate(1.0 - outPq / bgPq);
  }
  else
  {
    y = floor(lerp(luma, cur.x, cur.w) + 0.5);
  }
  float lc = odd ? l.z : l.y;
  float mc = odd ? m.z : m.y;
  float rc = odd ? r.z : r.y;
  float cAvg = (coverage > 1e-5)
      ? (0.25 * lc * l.w + 0.5 * mc * m.w + 0.25 * rc * r.w) / coverage
      : (float)chroma;
  float c = floor(lerp((float)chroma, cAvg, cWeight) + 0.5);
  luma = (uint)clamp(y, 0, 4095);
  chroma = (uint)clamp(c, 0, 4095);
  if ((uint)p.y * gW + (uint)p.x < gBits)
    chroma = (chroma & ~1u) | (bit ^ Parity(luma, chroma & ~1u));

  return float4(chroma >> 4, luma >> 4, ((chroma & 15) << 4) | (luma & 15), 255) / 255.0;
}
