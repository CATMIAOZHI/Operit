include_guard(GLOBAL)

include(FetchContent)

function(operit_normalize_source_token out_var token)
    string(TOLOWER "${token}" normalized_token)
    string(REGEX REPLACE "[^a-z0-9_.-]" "_" normalized_token "${normalized_token}")
    set(${out_var} "${normalized_token}" PARENT_SCOPE)
endfunction()

function(operit_git_ref_var out_var dependency_name git_ref)
    string(TOUPPER "${dependency_name}" dependency_key)
    string(REPLACE "-" "_" dependency_key "${dependency_key}")

    set(ref_var "OPERIT_${dependency_key}_GIT_REF")
    # Use FORCE so a stale CMake cache value (e.g. "master" or empty) from a
    # previous configure is always overwritten with the ref declared in the
    # current CMakeLists.txt. Without FORCE, NOT DEFINED would keep the old
    # cached value and pinning to a SHA would silently be ignored.
    set(${ref_var} "${git_ref}" CACHE STRING "Git ref used to fetch ${dependency_name}" FORCE)

    set(${out_var} "${ref_var}" PARENT_SCOPE)
endfunction()

function(operit_resolve_git_ref out_var repository git_ref)
    # CMake's built-in regex does not support {n} quantifiers. Match a 40-char
    # hex SHA by explicitly checking length and character class.
    string(LENGTH "${git_ref}" _ref_len)
    if(_ref_len EQUAL 40 AND "${git_ref}" MATCHES "^[0-9a-fA-F]+$")
        string(TOLOWER "${git_ref}" resolved_sha)
        set(${out_var} "${resolved_sha}" PARENT_SCOPE)
        return()
    endif()

    execute_process(
        COMMAND git ls-remote "${repository}" "${git_ref}" "refs/heads/${git_ref}" "refs/tags/${git_ref}"
        OUTPUT_VARIABLE remote_refs
        ERROR_VARIABLE remote_error
        RESULT_VARIABLE remote_result
        OUTPUT_STRIP_TRAILING_WHITESPACE
        ERROR_STRIP_TRAILING_WHITESPACE
    )

    if(NOT remote_result EQUAL 0 OR "${remote_refs}" STREQUAL "")
        message(FATAL_ERROR "Unable to resolve ${repository} ref '${git_ref}': ${remote_error}")
    endif()

    string(REGEX MATCH "^[0-9a-fA-F]+" resolved_sha "${remote_refs}")
    if("${resolved_sha}" STREQUAL "")
        message(FATAL_ERROR "Unable to parse ${repository} ref '${git_ref}' from: ${remote_refs}")
    endif()

    string(TOLOWER "${resolved_sha}" resolved_sha)
    set(${out_var} "${resolved_sha}" PARENT_SCOPE)
endfunction()

function(operit_github_archive_url out_var repository resolved_sha archive_format)
    set(repository_without_suffix "${repository}")
    string(REGEX REPLACE "\\.git$" "" repository_without_suffix "${repository_without_suffix}")
    string(REGEX REPLACE "^https://github.com/([^/]+)/(.+)$" "https://github.com/\\1/\\2/archive/${resolved_sha}.${archive_format}" archive_url "${repository_without_suffix}")

    if("${archive_url}" STREQUAL "${repository_without_suffix}")
        message(FATAL_ERROR "Only GitHub archive sources are supported by operit_github_archive_url: ${repository}")
    endif()

    set(${out_var} "${archive_url}" PARENT_SCOPE)
endfunction()

function(operit_declare_git_source dependency_name repository git_ref)
    cmake_parse_arguments(PARSE_ARGV 3 OPERIT "" "ARCHIVE_FORMAT" "")

    if("${OPERIT_ARCHIVE_FORMAT}" STREQUAL "")
        set(OPERIT_ARCHIVE_FORMAT "tar.gz")
    elseif(NOT "${OPERIT_ARCHIVE_FORMAT}" STREQUAL "tar.gz" AND NOT "${OPERIT_ARCHIVE_FORMAT}" STREQUAL "zip")
        message(FATAL_ERROR "Unsupported GitHub archive format '${OPERIT_ARCHIVE_FORMAT}' for ${dependency_name}")
    endif()

    operit_git_ref_var(ref_var "${dependency_name}" "${git_ref}")
    operit_resolve_git_ref(resolved_sha "${repository}" "${${ref_var}}")
    operit_github_archive_url(archive_url "${repository}" "${resolved_sha}" "${OPERIT_ARCHIVE_FORMAT}")
    operit_normalize_source_token(source_token "${dependency_name}-${resolved_sha}")

    # Each native build (variant and ABI: its own CMAKE_BINARY_DIR) gets its own source and build
    # directories. A build generates ABI-specific files (ncnn's layer registry), and a first
    # configure clears and unpacks the source again and patches it, so a shared one would be
    # rewritten under another build. The unpacking also makes temporary directories next to the
    # source, so each build has its own parent. A short hash keeps Windows paths short; it is
    # taken from the build's path relative to the source, so the same relative layout in another
    # checkout keeps the names stable for ccache (with CCACHE_BASEDIR).
    file(RELATIVE_PATH build_path "${CMAKE_SOURCE_DIR}" "${CMAKE_BINARY_DIR}")
    string(MD5 build_hash "${build_path}")
    string(SUBSTRING "${build_hash}" 0 8 build_hash)
    set(deps_root "${CMAKE_SOURCE_DIR}/.cxx/operit_deps/${build_hash}")
    set(source_dir "${deps_root}/${source_token}-src")
    set(binary_dir "${deps_root}/${source_token}-build")

    FetchContent_Declare(
        ${dependency_name}
        URL "${archive_url}"
        DOWNLOAD_EXTRACT_TIMESTAMP TRUE
        SOURCE_DIR "${source_dir}"
        BINARY_DIR "${binary_dir}"
        ${OPERIT_UNPARSED_ARGUMENTS}
    )
endfunction()

function(operit_populate_git_source out_source_dir out_binary_dir dependency_name)
    string(TOLOWER "${dependency_name}" dependency_var_prefix)

    FetchContent_GetProperties(${dependency_name})
    if(NOT ${dependency_var_prefix}_POPULATED)
        FetchContent_Populate(${dependency_name})
    endif()

    set(${out_source_dir} "${${dependency_var_prefix}_SOURCE_DIR}" PARENT_SCOPE)
    set(${out_binary_dir} "${${dependency_var_prefix}_BINARY_DIR}" PARENT_SCOPE)
endfunction()

function(operit_prepare_git_source out_source_dir out_binary_dir dependency_name repository git_ref)
    operit_declare_git_source("${dependency_name}" "${repository}" "${git_ref}" ${ARGN})
    operit_populate_git_source(${out_source_dir} ${out_binary_dir} "${dependency_name}")
    set(${out_source_dir} "${${out_source_dir}}" PARENT_SCOPE)
    set(${out_binary_dir} "${${out_binary_dir}}" PARENT_SCOPE)
endfunction()
