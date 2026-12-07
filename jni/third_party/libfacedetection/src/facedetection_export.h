#pragma once

/*
 * 手工补的导出宏头文件。
 *
 * 上游 libfacedetection 用 CMake 的 generate_export_header 生成这个文件，
 * 我们这个工程是手写 CMake、不跑那套逻辑，所以直接给一个空宏版本：
 * 静态链接进 libambergl.so，不需要 __attribute__((visibility))。
 */

#ifndef FACEDETECTION_EXPORT
#define FACEDETECTION_EXPORT
#endif
