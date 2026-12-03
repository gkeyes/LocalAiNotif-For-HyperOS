#pragma once
#include <MNN/MNNDefine.h>
#include <memory>

namespace MNN {
class Runtime;
// Each Llm owns its executor and reuses this runtime across prefill and decode sessions.
MNN_PUBLIC void enableLocalAiHexagonBody(const std::shared_ptr<Runtime>& runtime);
}
