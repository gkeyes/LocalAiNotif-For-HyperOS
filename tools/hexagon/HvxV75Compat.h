#pragma once

#include <hexagon_protos.h>
#include <hexagon_types.h>

// The v75 build uses the qfloat instructions and converts their results back
// to IEEE lane representations at each kernel operation boundary.
static inline HVX_Vector localai_hvx_add_sf(HVX_Vector lhs, HVX_Vector rhs) {
    return Q6_Vsf_equals_Vqf32(Q6_Vqf32_vadd_VsfVsf(lhs, rhs));
}

static inline HVX_Vector localai_hvx_sub_sf(HVX_Vector lhs, HVX_Vector rhs) {
    return Q6_Vsf_equals_Vqf32(Q6_Vqf32_vsub_VsfVsf(lhs, rhs));
}

static inline HVX_Vector localai_hvx_mul_sf(HVX_Vector lhs, HVX_Vector rhs) {
    return Q6_Vsf_equals_Vqf32(Q6_Vqf32_vmpy_VsfVsf(lhs, rhs));
}

// Widen by multiplying by half-precision 1.0. Keep the even and odd lane
// ordering used by MNN's gamma and beta packing.
static inline HVX_VectorPair localai_hvx_widen_half(HVX_Vector value) {
    const HVX_Vector one = Q6_Vh_vsplat_R(0x3c00);
    const HVX_VectorPair widened = Q6_Wqf32_vmpy_VhfVhf(value, one);
    return Q6_W_vcombine_VV(Q6_Vsf_equals_Vqf32(Q6_V_hi_W(widened)),
                            Q6_Vsf_equals_Vqf32(Q6_V_lo_W(widened)));
}

static inline HVX_Vector localai_hvx_narrow_half(HVX_Vector lo, HVX_Vector hi) {
    const HVX_Vector zero = Q6_V_vzero();
    return Q6_Vhf_equals_Wqf32(Q6_W_vcombine_VV(Q6_Vqf32_vadd_VsfVsf(hi, zero),
                                              Q6_Vqf32_vadd_VsfVsf(lo, zero)));
}

static inline HVX_Vector localai_hvx_add_hf(HVX_Vector lhs, HVX_Vector rhs) {
    return Q6_Vhf_equals_Vqf16(Q6_Vqf16_vadd_VhfVhf(lhs, rhs));
}

static inline HVX_Vector localai_hvx_sub_hf(HVX_Vector lhs, HVX_Vector rhs) {
    return Q6_Vhf_equals_Vqf16(Q6_Vqf16_vsub_VhfVhf(lhs, rhs));
}

static inline HVX_Vector localai_hvx_mul_hf(HVX_Vector lhs, HVX_Vector rhs) {
    return Q6_Vhf_equals_Vqf16(Q6_Vqf16_vmpy_VhfVhf(lhs, rhs));
}

static inline HVX_Vector localai_hvx_mulacc_hf(HVX_Vector acc, HVX_Vector lhs, HVX_Vector rhs) {
    return Q6_Vhf_equals_Vqf16(Q6_Vqf16_vadd_Vqf16Vhf(Q6_Vqf16_vmpy_VhfVhf(lhs, rhs), acc));
}

#undef Q6_Vsf_vadd_VsfVsf
#define Q6_Vsf_vadd_VsfVsf localai_hvx_add_sf
#undef Q6_Vsf_vsub_VsfVsf
#define Q6_Vsf_vsub_VsfVsf localai_hvx_sub_sf
#undef Q6_Vsf_vmpy_VsfVsf
#define Q6_Vsf_vmpy_VsfVsf localai_hvx_mul_sf
#undef Q6_Wsf_vcvt_Vhf
#define Q6_Wsf_vcvt_Vhf localai_hvx_widen_half
#undef Q6_Vhf_vcvt_VsfVsf
#define Q6_Vhf_vcvt_VsfVsf localai_hvx_narrow_half
#undef Q6_Vhf_vadd_VhfVhf
#define Q6_Vhf_vadd_VhfVhf localai_hvx_add_hf
#undef Q6_Vhf_vsub_VhfVhf
#define Q6_Vhf_vsub_VhfVhf localai_hvx_sub_hf
#undef Q6_Vhf_vmpy_VhfVhf
#define Q6_Vhf_vmpy_VhfVhf localai_hvx_mul_hf
#undef Q6_Vhf_vmpyacc_VhfVhfVhf
#define Q6_Vhf_vmpyacc_VhfVhfVhf localai_hvx_mulacc_hf
#undef Q6_Vhf_vcvt_Vh
#define Q6_Vhf_vcvt_Vh Q6_Vhf_equals_Vh
#undef Q6_Vhf_vfmax_VhfVhf
#define Q6_Vhf_vfmax_VhfVhf Q6_Vhf_vmax_VhfVhf
#undef Q6_Vhf_vfmin_VhfVhf
#define Q6_Vhf_vfmin_VhfVhf Q6_Vhf_vmin_VhfVhf
