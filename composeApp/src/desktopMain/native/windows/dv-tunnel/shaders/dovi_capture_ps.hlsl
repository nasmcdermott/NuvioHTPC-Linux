/*
 *  Nuvio HTPC TV-led Dolby Vision SDR frame capture pixel shader.
 *  Unpacks 12-bit 4:2:2 YCbCr/IPTPQc2 from the DV carrier texture, converts
 *  through the stream's inverse colour matrices and ST 2084 EOTF to linear
 *  BT.709, tone-maps HDR highlights to SDR, and outputs sRGB RGBA8.
 *
 *  SPDX-License-Identifier: GPL-2.0-or-later
 */

Texture2D<float4> gFrame : register(t0);
cbuffer CaptureParams : register(b0)
{
  float4 gFromCodes[3];
  float4 gFromSource[3];
  float4 gOffset;
  uint gPicLeft;
  uint gPicTop;
  uint gPicWidth;
  uint gPicHeight;
  uint gDstWidth;
  uint gDstHeight;
  uint gFrameWidth;
  uint gFrameHeight;
};

float3 Apply(float4 m[3], float3 v)
{
  return float3(dot(m[0].xyz, v), dot(m[1].xyz, v), dot(m[2].xyz, v));
}

float3 PqToLinear(float3 pq)
{
  float3 p = pow(max(pq, 0.0), 1.0 / 78.84375);
  return pow(max(p - 0.8359375, 0.0) / max(18.8515625 - 18.6875 * p, 1e-6),
             1.0 / 0.1593017578125);
}

float3 LinearToSrgb(float3 c)
{
  float3 lo = c * 12.92;
  float3 hi = 1.055 * pow(max(c, 0.0), 1.0 / 2.4) - 0.055;
  return c <= 0.0031308 ? lo : hi;
}

float3 SampleLinear709(int sx, int sy)
{
  int maxX = (int)gFrameWidth - 1;
  int maxY = (int)gFrameHeight - 1;
  int cy = clamp(sy, 0, maxY);
  int ex = clamp(sx & ~1, 0, maxX);
  int ox = min(ex + 1, maxX);

  float4 fEven = gFrame.Load(int3(ex, cy, 0));
  float4 fOdd = gFrame.Load(int3(ox, cy, 0));
  uint3 bEven = (uint3)round(fEven.rgb * 255.0);
  uint3 bOdd = (uint3)round(fOdd.rgb * 255.0);

  uint yEven = bEven.g * 16u + (bEven.b & 15u);
  uint cb = bEven.r * 16u + (bEven.b >> 4u);
  uint yOdd = bOdd.g * 16u + (bOdd.b & 15u);
  uint cr = bOdd.r * 16u + (bOdd.b >> 4u);
  uint yVal = ((sx & 1) != 0) ? yOdd : yEven;

  float3 codes = float3((float)yVal, (float)cb, (float)cr) / 4096.0 - gOffset.xyz;
  float3 pq = saturate(Apply(gFromCodes, codes));
  float3 linSource = PqToLinear(pq);
  return max(Apply(gFromSource, linSource), 0.0);
}

float4 main(float4 pos : SV_Position) : SV_Target
{
  uint ox = (uint)pos.x;
  uint oy = (uint)pos.y;
  if (ox >= gDstWidth || oy >= gDstHeight || gPicWidth == 0u || gPicHeight == 0u)
    return float4(0.0, 0.0, 0.0, 1.0);

  // 2x2 stratified box filter inside the source pixel footprint for clean 4K -> 1080p downscale.
  float fx0 = (float)gPicLeft + ((float)ox / (float)gDstWidth) * (float)gPicWidth;
  float fx1 = (float)gPicLeft + ((float)(ox + 1u) / (float)gDstWidth) * (float)gPicWidth;
  float fy0 = (float)gPicTop + ((float)oy / (float)gDstHeight) * (float)gPicHeight;
  float fy1 = (float)gPicTop + ((float)(oy + 1u) / (float)gDstHeight) * (float)gPicHeight;

  int sxA = (int)floor(lerp(fx0, fx1, 0.25));
  int sxB = (int)floor(lerp(fx0, fx1, 0.75));
  int syA = (int)floor(lerp(fy0, fy1, 0.25));
  int syB = (int)floor(lerp(fy0, fy1, 0.75));

  float3 lin = 0.25 * (SampleLinear709(sxA, syA) + SampleLinear709(sxB, syA) +
                       SampleLinear709(sxA, syB) + SampleLinear709(sxB, syB));

  // Scale PQ linear (1.0 = 10000 nits) to SDR reference (160 nits -> 1.0) and roll off highlights
  // with extended Reinhard (Lwhite = 5.0 -> 800 nits) so cinema faces stay well-exposed.
  float3 x = lin * (10000.0 / 160.0);
  float3 mapped = x * (1.0 + x * 0.04) / (1.0 + x);
  return float4(LinearToSrgb(saturate(mapped)), 1.0);
}
