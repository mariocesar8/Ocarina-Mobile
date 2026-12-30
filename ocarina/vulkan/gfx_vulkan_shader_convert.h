// Ocarina Mobile — conversor GLSL (gerado via prism a partir dos templates
// OpenGL do libultraship) -> GLSL 450 para Vulkan/SPIR-V.
//
// Fase 3 da Vulkan beta. Header puro (só std), sem dependência de Vulkan,
// SDL ou prism: pode ser testado no host com um caso conhecido.
//
// O backend gera o GLSL com o mesmo template prism do OpenGL, mas com
// contexto de dialeto "core" (#version 450, in/out, texture(), vOutColor,
// opengles=false — logo sem o hack gl_Position.z *= 0.3 do GLES). Este
// conversor então injeta o que o SPIR-V exige e o GLSL ES não tinha:
//  - layout(location=N) fixo por semântica em atributos e varyings
//    (VS out e FS in com a mesma numeração);
//  - layout(location=0) na saída de cor;
//  - layout(set=0, binding=N) nos até 6 samplers (binding = índice do slot
//    usado em todo o Fast3D: 0/1 texel, 2/3 máscara, 4/5 blend);
//  - os 5 uniforms soltos viram um bloco push_constant (32 bytes, layout
//    std430: int[2] ocupa 8 bytes), mantendo os nomes usados no corpo;
//  - gl_Position.y negado no VS: o jogo produz NDC y-para-cima, o Vulkan
//    é y-para-baixo. Negar no shader dispensa viewport de altura negativa
//    (VK_KHR_maintenance1/core 1.1), mantendo o piso Vulkan 1.0. O
//    GetClipParameters reporta invertY=false (como Metal/D3D) e o
//    viewport/scissor são convertidos no backend (y' = H - y - height).
//    Winding inverte, mas o cull é NONE (culling é feito na CPU).
#pragma once

#include <regex>
#include <string>

namespace Fast {
namespace VulkanShaderConvert {

// Versão do conversor: entra na chave do cache de SPIR-V em disco. Mudar a
// conversão = incrementar aqui para invalidar caches antigos.
inline constexpr int kConverterVersion = 2;

// Locations fixas por semântica. aInputN/vInputN = 8 + N (N >= 1).
inline int AttributeLocation(const std::string& name) {
    if (name == "aVtxPos" || name == "vVtxPos") return 0;
    if (name == "aTexCoord0" || name == "vTexCoord0") return 1;
    if (name == "aTexClampS0" || name == "vTexClampS0") return 2;
    if (name == "aTexClampT0" || name == "vTexClampT0") return 3;
    if (name == "aTexCoord1" || name == "vTexCoord1") return 4;
    if (name == "aTexClampS1" || name == "vTexClampS1") return 5;
    if (name == "aTexClampT1" || name == "vTexClampT1") return 6;
    if (name == "aFog" || name == "vFog") return 7;
    if (name == "aGrayscaleColor" || name == "vGrayscaleColor") return 8;
    const std::string inputPrefix = (name.rfind("aInput", 0) == 0) ? "aInput" : "vInput";
    if (name.rfind(inputPrefix, 0) == 0 && name.size() > inputPrefix.size()) {
        int n = std::stoi(name.substr(inputPrefix.size()));
        if (n >= 1) return 8 + n;
    }
    return -1;
}

inline int SamplerBinding(const std::string& name) {
    if (name == "uTex0") return 0;
    if (name == "uTex1") return 1;
    if (name == "uTexMask0") return 2;
    if (name == "uTexMask1") return 3;
    if (name == "uTexBlend0") return 4;
    if (name == "uTexBlend1") return 5;
    return -1;
}

namespace detail {

// Adiciona layout(location=N) às declarações `in|out <tipo> <nome>;` cujos
// nomes são conhecidos. Declarações desconhecidas ficam intactas (o glslang
// acusaria location faltante, e o backend loga o erro sem abortar).
inline std::string AddLocations(const std::string& src) {
    static const std::regex decl(R"(\b(in|out)\s+(vec[234]|float)\s+([A-Za-z_][A-Za-z0-9_]*)\s*;)");
    std::string out;
    std::sregex_iterator it(src.begin(), src.end(), decl), end;
    size_t last = 0;
    for (; it != end; ++it) {
        const std::smatch& m = *it;
        int location = AttributeLocation(m[3].str());
        out.append(src, last, (size_t)m.position() - last);
        if (location >= 0) {
            out += "layout(location = " + std::to_string(location) + ") " + m.str();
        } else {
            out += m.str();
        }
        last = (size_t)m.position() + (size_t)m.length();
    }
    out.append(src, last, std::string::npos);
    return out;
}

inline std::string ReplaceAll(std::string src, const std::string& from, const std::string& to) {
    size_t pos = 0;
    while ((pos = src.find(from, pos)) != std::string::npos) {
        src.replace(pos, from.size(), to);
        pos += to.size();
    }
    return src;
}

} // namespace detail

inline std::string ConvertVertexShader(const std::string& glsl) {
    std::string out = detail::AddLocations(glsl);
    // NDC y-para-cima (jogo) -> y-para-baixo (Vulkan). Ver cabeçalho.
    out = detail::ReplaceAll(out, "gl_Position = aVtxPos;",
                             "gl_Position = aVtxPos;\n    gl_Position.y = -gl_Position.y;");
    return out;
}

inline std::string ConvertFragmentShader(const std::string& glsl) {
    std::string out = detail::AddLocations(glsl);

    out = detail::ReplaceAll(out, "out vec4 vOutColor;", "layout(location = 0) out vec4 vOutColor;");

    static const char* kSamplers[] = { "uTex0", "uTex1", "uTexMask0", "uTexMask1", "uTexBlend0", "uTexBlend1" };
    for (const char* name : kSamplers) {
        std::string decl = std::string("uniform sampler2D ") + name + ";";
        std::string withBinding = "layout(set = 0, binding = " + std::to_string(SamplerBinding(name)) +
                                  ") uniform sampler2D " + name + ";";
        out = detail::ReplaceAll(out, decl, withBinding);
    }

    // Uniforms soltos -> push constants (nomes preservados). O bloco é
    // inserido no lugar da primeira declaração; as demais são removidas.
    static const char* kPushBlock =
        "layout(push_constant, std430) uniform Fast3DPushConstants {\n"
        "    int frame_count;\n"
        "    float noise_scale;\n"
        "    int texture_width[2];\n"
        "    int texture_height[2];\n"
        "    int texture_filtering[2];\n"
        "};";
    out = detail::ReplaceAll(out, "uniform int frame_count;", kPushBlock);
    out = detail::ReplaceAll(out, "uniform float noise_scale;", "");
    out = detail::ReplaceAll(out, "uniform int texture_width[2];", "");
    out = detail::ReplaceAll(out, "uniform int texture_height[2];", "");
    out = detail::ReplaceAll(out, "uniform int texture_filtering[2];", "");

    // Literal inteiro em construtor float: aceito no GLSL ES, não no 450.
    out = detail::ReplaceAll(out, "vec4(0, 0, 0, 0)", "vec4(0.0)");

    return out;
}

} // namespace VulkanShaderConvert
} // namespace Fast
