// Pre-included only when compiling the pinned MNN HexagonBackend.cpp.
#pragma once
#include "HexagonExecutionFactory.hpp"

namespace MNN {
namespace LocalAiHexagonDispatch {
decltype(HexagonExecutionFactory::create) create;
}
}

#define HexagonExecutionFactory LocalAiHexagonDispatch
