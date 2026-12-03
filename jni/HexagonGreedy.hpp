#pragma once

#include <MNN/expr/Module.hpp>
#include <MNN_generated.h>
#include <algorithm>
#include "core/FileLoader.hpp"

namespace MNN {
namespace LocalAiHexagonGreedy {

// Keep the downloaded graph and its external weights intact. The only graph
// output consumed by greedy decoding is now one INT32 token ID per logits row.
inline bool appendTopOne(NetT& net) {
    auto logits = std::find(net.tensorName.begin(), net.tensorName.end(), "logits");
    auto output = std::find(net.outputName.begin(), net.outputName.end(), "logits");
    if (logits == net.tensorName.end() || output == net.outputName.end()) return false;
    const int logitsId = static_cast<int>(logits - net.tensorName.begin());
    const int kId = static_cast<int>(net.tensorName.size());
    const int valueId = kId + 1;
    const int tokenId = kId + 2;
    net.tensorName.insert(net.tensorName.end(), {"localai_top_k", "localai_top_score", "localai_token_id"});
    *output = "localai_token_id";
    net.tensorNumber = static_cast<int>(net.tensorName.size());

    std::unique_ptr<OpT> constant(new OpT);
    constant->name = "localai_top_k";
    constant->type = OpType_Const;
    constant->outputIndexes = {kId};
    auto* blob = new BlobT;
    blob->dims = {1};
    blob->dataType = DataType_DT_INT32;
    blob->dataFormat = MNN_DATA_FORMAT_NCHW;
    blob->int32s = {1};
    constant->main.type = OpParameter_Blob;
    constant->main.value = blob;
    net.oplists.emplace_back(std::move(constant));

    std::unique_ptr<OpT> top(new OpT);
    top->name = "localai_greedy_top1";
    top->type = OpType_TopKV2;
    top->main.type = OpParameter_TopKV2;
    top->main.value = new TopKV2T; // largest=true, along the last (vocabulary) dimension
    top->inputIndexes = {logitsId, kId};
    top->outputIndexes = {valueId, tokenId};
    net.oplists.emplace_back(std::move(top));
    return true;
}

inline Express::Module* load(const std::vector<std::string>& inputs, std::vector<std::string> outputs,
                             const char* path, const std::shared_ptr<Express::Executor::RuntimeManager>& runtime,
                             const Express::Module::Config* config) {
    flatbuffers::FlatBufferBuilder builder;
    {
        FileLoader loader(path, true);
        AutoStorage<uint8_t> buffer;
        if (!loader.valid() || !loader.read() || !loader.merge(buffer)) return nullptr;
        flatbuffers::Verifier verifier(buffer.get(), buffer.size());
        if (!VerifyNetBuffer(verifier)) return nullptr;
        auto net = UnPackNet(buffer.get());
        if (outputs.empty() || outputs.front() != "logits" || !appendTopOne(*net)) return nullptr;
        FinishNetBuffer(builder, Net::Pack(builder, net.get()));
    }
    outputs.front() = "localai_token_id";
    return Express::Module::load(inputs, outputs, builder.GetBufferPointer(), builder.GetSize(), runtime, config);
}

inline int readToken(Express::VARP tokens, int offset, int size) {
    const auto* info = tokens.get() ? tokens->getInfo() : nullptr;
    if (!info || info->type != halide_type_of<int32_t>() || info->dim.empty() ||
        info->dim.back() != 1 || offset < 0 || offset >= info->size || size < 0 || size > 1) return -1;
    // MNN supplies a row offset for padded prefill. Otherwise greedy sampling
    // reads the first row, just as the upstream sampler does.
    const auto* ids = tokens->readMap<int32_t>();
    return ids ? ids[offset] : -1;
}

} // namespace LocalAiHexagonGreedy
} // namespace MNN
