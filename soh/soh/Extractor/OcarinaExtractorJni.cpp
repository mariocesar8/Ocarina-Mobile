// Ocarina Mobile: JNI da extração da ROM no launcher (serviço Android).
// Uma extração por vez (chdir é global do processo e o ZAPD usa singleton).
#ifdef __ANDROID__

#include <jni.h>

#include <atomic>
#include <mutex>
#include <string>

#include "Extract.h"

namespace {
std::atomic<size_t> gExtractCount{0};
std::atomic<size_t> gTotalExtract{0};
std::atomic<int> gStage{0}; // 0 parado, 1 validando, 2 extraindo, 3 finalizando
std::mutex gExtractMutex;

std::string JStringToString(JNIEnv* env, jstring value) {
    if (value == nullptr) {
        return "";
    }
    const char* chars = env->GetStringUTFChars(value, nullptr);
    std::string result = chars == nullptr ? "" : chars;
    if (chars != nullptr) {
        env->ReleaseStringUTFChars(value, chars);
    }
    return result;
}
} // namespace

extern "C" JNIEXPORT jint JNICALL Java_com_dishii_soh_OcarinaExtractor_nativeExtractRom(
    JNIEnv* env, jclass clazz, jstring romPath, jstring dataRootPath, jstring tempBasePath) {
    (void)clazz;
    std::unique_lock<std::mutex> lock(gExtractMutex, std::try_to_lock);
    if (!lock.owns_lock()) {
        return 5; // RESULT_BUSY
    }
    std::string rom = JStringToString(env, romPath);
    std::string dataRoot = JStringToString(env, dataRootPath);
    std::string tempBase = JStringToString(env, tempBasePath);
    if (rom.empty() || dataRoot.empty() || tempBase.empty()) {
        return 4;
    }

    gExtractCount = 0;
    gTotalExtract = 0;
    gStage = 1;
    Extractor extractor;
    int result = extractor.PrepareRomFile(rom);
    if (result != 0) {
        gStage = 0;
        return result;
    }
    gStage = 2;
    result = extractor.CallZapdStandalone(dataRoot, dataRoot, tempBase, &gExtractCount,
                                          &gTotalExtract);
    gStage = result == 0 ? 3 : 0;
    if (result == 0) {
        gStage = 0;
    }
    return result;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_dishii_soh_OcarinaExtractor_nativeExtractProgress(JNIEnv* env, jclass clazz) {
    (void)clazz;
    jintArray result = env->NewIntArray(3);
    if (result == nullptr) {
        return nullptr;
    }
    jint values[3] = { gStage.load(), (jint)gExtractCount.load(), (jint)gTotalExtract.load() };
    env->SetIntArrayRegion(result, 0, 3, values);
    return result;
}

#endif // __ANDROID__
