if(NOT CMAKE_CURRENT_SOURCE_DIR STREQUAL CMAKE_SOURCE_DIR)
    return()
endif()

function(localai_configure_v75_worker_pool)
    set(upstream "${CMAKE_CURRENT_SOURCE_DIR}/src/dsp/worker_pool.cc")
    set(patch_file "${CMAKE_CURRENT_FUNCTION_LIST_DIR}/worker-pool-v75.patch")
    set(normalized "${CMAKE_CURRENT_BINARY_DIR}/worker_pool_upstream.cc")
    set(patched "${CMAKE_CURRENT_BINARY_DIR}/worker_pool_v75.cc")
    get_target_property(sources htp_ops_skel SOURCES)
    if(NOT upstream IN_LIST sources)
        message(FATAL_ERROR "MNN Hexagon worker pool not found in the pinned source tree")
    endif()

    find_program(PATCH_PROGRAM patch REQUIRED)
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${upstream}" "${patch_file}")
    # The DSP build can run under WSL against an MNN checkout with CRLF line endings.
    file(READ "${upstream}" source_text)
    string(REPLACE "\r\n" "\n" source_text "${source_text}")
    file(WRITE "${normalized}" "${source_text}")
    execute_process(COMMAND "${PATCH_PROGRAM}" --batch --fuzz=0 -o "${patched}.tmp" "${normalized}"
        -i "${patch_file}" COMMAND_ERROR_IS_FATAL ANY)
    configure_file("${patched}.tmp" "${patched}" COPYONLY)
    list(REMOVE_ITEM sources "${upstream}")
    set_property(TARGET htp_ops_skel PROPERTY SOURCES "${sources};${patched}")

    # Override MNN's -mhvx-ieee-fp. The direct IEEE operations return zeros on SM8650.
    target_compile_options(htp_ops_skel PRIVATE -mno-hvx-ieee-fp
        "-include${CMAKE_CURRENT_FUNCTION_LIST_DIR}/HvxV75Compat.h")
endfunction()

cmake_language(DEFER CALL localai_configure_v75_worker_pool)
