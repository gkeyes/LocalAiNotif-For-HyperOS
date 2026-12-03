#include "HexagonModelRoute.hpp"
#include "HexagonExecutionFactory.hpp"
#include "core/Backend.hpp"
#include "MNN_generated.h"
#include <algorithm>
#include <mutex>

namespace MNN {
namespace {
std::mutex routeMutex;
std::vector<std::weak_ptr<Runtime>> bodyRuntimes;

bool usesNpuBody(const Runtime* runtime) {
    std::lock_guard<std::mutex> lock(routeMutex);
    return std::any_of(bodyRuntimes.begin(), bodyRuntimes.end(),
                       [runtime](const std::weak_ptr<Runtime>& entry) { return entry.lock().get() == runtime; });
}

// A null creator asks MNN to try the CPU for this individual op. For a required
// body op, fail the session at resize instead so Java can retry the entire request.
class UnsupportedBodyOp final : public Execution {
public:
    using Execution::Execution;
    ErrorCode onResize(const std::vector<Tensor*>&, const std::vector<Tensor*>&) override { return NOT_SUPPORT; }
    ErrorCode onExecute(const std::vector<Tensor*>&, const std::vector<Tensor*>&) override { return NOT_SUPPORT; }
};

bool isBodyOp(OpType type, const std::vector<Tensor*>& inputs) {
    switch (type) {
        case OpType_Convolution:
        case OpType_FusedLinear:
        case OpType_LinearAttention:
        case OpType_Attention:
        case OpType_RoPE:
        case OpType_LayerNorm:
        case OpType_GatedRMSNorm:
        case OpType_TopKV2:
            return true;
        case OpType_BinaryOp:
        case OpType_UnaryOp:
            return !inputs.empty() && inputs.front()->getType().code == halide_type_float;
        default:
            return false;
    }
}
} // namespace

void enableLocalAiHexagonBody(const std::shared_ptr<Runtime>& runtime) {
    std::lock_guard<std::mutex> lock(routeMutex);
    bodyRuntimes.erase(std::remove_if(bodyRuntimes.begin(), bodyRuntimes.end(),
                                      [](const std::weak_ptr<Runtime>& entry) { return entry.expired(); }), bodyRuntimes.end());
    bodyRuntimes.emplace_back(runtime);
}

namespace LocalAiHexagonDispatch {
Execution* create(const Op* op, const std::vector<Tensor*>& inputs,
                  const std::vector<Tensor*>& outputs, Backend* backend) {
    if (!op) return nullptr;
    const bool full = usesNpuBody(backend->getRuntime());
    if (!full && op->type() != OpType_Convolution && op->type() != OpType_GatedRMSNorm) return nullptr;

    auto* execution = HexagonExecutionFactory::create(op, inputs, outputs, backend);
    if (full && !execution && isBodyOp(op->type(), inputs)) {
        MNN_ERROR("LocalAiNotif: required Hexagon body op unavailable: %s\n", EnumNameOpType(op->type()));
        return new UnsupportedBodyOp(backend);
    }
    return execution;
}
} // namespace LocalAiHexagonDispatch
} // namespace MNN
