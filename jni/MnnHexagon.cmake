if(NOT CMAKE_CURRENT_SOURCE_DIR STREQUAL CMAKE_SOURCE_DIR)
    return()
endif()

function(localai_configure_hexagon)
    get_target_property(sources MNN_Hexagon SOURCES)
    set(backend "${CMAKE_SOURCE_DIR}/source/backend/hexagon/backend/HexagonBackend.cpp")
    if(NOT backend IN_LIST sources)
        message(FATAL_ERROR "MNN Hexagon backend not found in the pinned source tree")
    endif()
    # Intercept only the backend's dispatch call. Keep the pinned upstream factory and kernels intact.
    set_property(SOURCE "${backend}" TARGET_DIRECTORY MNN_Hexagon APPEND PROPERTY
        COMPILE_OPTIONS "-include${CMAKE_CURRENT_FUNCTION_LIST_DIR}/HexagonDispatch.hpp")
    target_sources(MNN_Hexagon PRIVATE "${CMAKE_CURRENT_FUNCTION_LIST_DIR}/HexagonProjectionFactory.cpp")

    # Apply the two LLM integration points to a build-local copy of the pinned source.
    set(llm_dir "${CMAKE_SOURCE_DIR}/transformers/llm/engine/src")
    set(greedy_patch "${CMAKE_CURRENT_FUNCTION_LIST_DIR}/HexagonGreedy.patch")
    set(greedy_llm "${CMAKE_CURRENT_BINARY_DIR}/localai-llm.cpp")
    find_program(PATCH_PROGRAM patch REQUIRED)
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${llm_dir}/llm.cpp" "${greedy_patch}")
    execute_process(COMMAND "${PATCH_PROGRAM}" --batch --fuzz=0 -o "${greedy_llm}.tmp" "${llm_dir}/llm.cpp"
        -i "${greedy_patch}" COMMAND_ERROR_IS_FATAL ANY)
    configure_file("${greedy_llm}.tmp" "${greedy_llm}" COPYONLY)
    get_target_property(llm_sources llm SOURCES)
    list(REMOVE_ITEM llm_sources "${llm_dir}/llm.cpp")
    set_property(TARGET llm PROPERTY SOURCES "${llm_sources};${greedy_llm}")
    set_property(SOURCE "${greedy_llm}" TARGET_DIRECTORY llm APPEND PROPERTY
        INCLUDE_DIRECTORIES "${llm_dir}" "${CMAKE_CURRENT_FUNCTION_LIST_DIR}")
endfunction()

cmake_language(DEFER CALL localai_configure_hexagon)
