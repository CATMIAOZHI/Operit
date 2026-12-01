---
For_Agent: native dependency FetchContent migration notes
---

# Native Dependency FetchContent

## 旧状况

- `ufbx`、`Bullet3`、`Saba`、`ncnn`、`llama.cpp`、`sherpa-ncnn`、WAMR、QuickJS 和 MNN 由 Git 子模块固定到仓库路径
- MNN 的 KleidiAI 子依赖原本由 MNN CMake 在深层构建目录中下载
- `sherpa-ncnn` 内置的 `ncnn.cmake` 使用固定 zip 包

## 本次意图

- 将这些原生依赖改成 CMake `FetchContent`
- 依赖固定到具体 commit SHA（见 `cmake/NATIVE_DEPENDENCY_LOCK.md`），通过 `CMakeLists.txt` 声明而非命令行参数覆盖
  （最初的方案是跟随上游主分支、每次配置解析远端 ref，已改为固定 SHA）
- FetchContent 源码和构建目录落在各模块 `.cxx/operit_deps`，降低 Windows native build 路径长度；
  每个原生构建（变体 + ABI，即各自的 `CMAKE_BINARY_DIR`）各用一个 8 位哈希子目录，
  `operit_deps/<哈希>/<依赖>-<SHA>-{src,build}`，解包临时目录也在其中，x86_64 模拟器包和 arm64 包互不覆盖

## 作用域

- `.gitmodules`
- `llama/CMakeLists.txt`
- `quickjs/src/main/cpp/CMakeLists.txt`
- `mnn/CMakeLists.txt`
- `cmake/operit_git_source.cmake`
- `app/src/main/cpp/cmake/ncnn.cmake`
- `app/src/main/cpp/CMakeLists.txt`
- 开发构建文档

## 状态

[DONE]
