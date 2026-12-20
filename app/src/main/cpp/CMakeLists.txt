add_library(pepsiman_frontend SHARED frontend.cpp)
target_include_directories(pepsiman_frontend PRIVATE "${CMAKE_SOURCE_DIR}/dep/libretro-common/include")
target_link_libraries(pepsiman_frontend PRIVATE swanstation_libretro log)
set_target_properties(pepsiman_frontend PROPERTIES OUTPUT_NAME "pepsiman_frontend")
