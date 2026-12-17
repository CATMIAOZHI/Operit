#include <jni.h>
#include <GLES2/gl2.h>
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <memory>
#include <string>
#include <CubismFramework.hpp>
#include <ICubismAllocator.hpp>
#include <Id/CubismIdManager.hpp>
#include <Model/CubismUserModel.hpp>
#include <Motion/CubismMotion.hpp>
#include <Rendering/OpenGL/CubismOffscreenManager_OpenGLES2.hpp>
#include <Rendering/OpenGL/CubismRenderer_OpenGLES2.hpp>

using namespace Live2D::Cubism::Framework;
using namespace Live2D::Cubism::Framework::Rendering;
namespace Core = Live2D::Cubism::Core;

namespace {
// All framework calls share the same EGL thread and context.
struct Allocator final : ICubismAllocator {
    void* Allocate(csmSizeType n) override { return malloc(n); }
    void Deallocate(void* p) override { free(p); }
    void* AllocateAligned(csmSizeType n, csmUint32 alignment) override {
        void* p = nullptr;
        return posix_memalign(&p, alignment, n) == 0 ? p : nullptr;
    }
    void DeallocateAligned(void* p) override { free(p); }
};

std::string assets;
csmByte* shader(const std::string name, csmSizeInt* size) {
    *size = 0;
    std::unique_ptr<FILE, decltype(&fclose)> file(fopen((assets + name).c_str(), "rb"), fclose);
    if (!file || fseek(file.get(), 0, SEEK_END)) return nullptr;
    const auto length = ftell(file.get());
    if (length <= 0 || length > 1024 * 1024) return nullptr;
    rewind(file.get());
    auto bytes = std::make_unique<csmByte[]>(length + 1);
    if (fread(bytes.get(), 1, length, file.get()) != length) return nullptr;
    *size = length;
    return bytes.release();
}

struct Bytes {
    JNIEnv* env;
    jbyteArray array;
    csmSizeInt size;
    csmByte* data;
    Bytes(JNIEnv* e, jbyteArray a) : env(e), array(a), size(e->GetArrayLength(a)),
        data(reinterpret_cast<csmByte*>(e->GetByteArrayElements(a, nullptr))) {}
    ~Bytes() {
        if (data) env->ReleaseByteArrayElements(array, reinterpret_cast<jbyte*>(data), JNI_ABORT);
    }
};

CubismIdHandle id(const char* name) { return CubismFramework::GetIdManager()->GetId(name); }

void readIds(JNIEnv* env, jobjectArray names, csmVector<CubismIdHandle>& ids) {
    const jsize count = env->GetArrayLength(names);
    for (jsize i = 0; i < count; ++i) {
        auto name = static_cast<jstring>(env->GetObjectArrayElement(names, i));
        auto text = env->GetStringUTFChars(name, nullptr);
        ids.PushBack(id(text));
        env->ReleaseStringUTFChars(name, text);
        env->DeleteLocalRef(name);
    }
}

struct Avatar final : CubismUserModel {
    csmVector<CubismIdHandle> eyes, lips, hits;
    CubismIdHandle eyeX = id("ParamEyeBallX"), eyeY = id("ParamEyeBallY");
    CubismIdHandle angleX = id("ParamAngleX"), angleY = id("ParamAngleY"), breath = id("ParamBreath");
    float time = 0;
    int width = 1, height = 1;
    CubismRenderer_OpenGLES2* renderer() { return GetRenderer<CubismRenderer_OpenGLES2>(); }
    bool hasPhysics() const { return _physics != nullptr; }
    bool hasPose() const { return _pose != nullptr; }

    void effects() {
        if (eyes.GetSize()) {
            _eyeBlink = CubismEyeBlink::Create();
            _eyeBlink->SetParameterIds(eyes);
        }
        if (!lips.GetSize()) lips.PushBack(id("ParamMouthOpenY"));
    }

    bool play(const Bytes& bytes, float fadeIn, float fadeOut) {
        auto motion = CubismMotion::Create(bytes.data, bytes.size, nullptr, nullptr, true);
        if (!motion) return false;
        if (fadeIn >= 0) motion->SetFadeInTime(fadeIn);
        if (fadeOut >= 0) motion->SetFadeOutTime(fadeOut);
        motion->SetEffectIds(eyes, lips);
        _motionManager->StartMotion(motion, true);
        return true;
    }

    void expression(const Bytes* bytes) {
        if (bytes) {
            auto motion = LoadExpression(bytes->data, bytes->size, "");
            if (motion) _expressionManager->StartMotion(motion, true);
        } else {
            _expressionManager->StopAllMotions();
        }
    }

    void transform(float scale, float x, float y) {
        Core::csmVector2 canvas{}, origin{};
        float unit;
        Core::csmReadCanvasInfo(_model->GetModel(), &canvas, &origin, &unit);
        const float fit = scale * std::min(width / canvas.X, height / canvas.Y);
        _modelMatrix->Scale(2 * unit * fit / width, 2 * unit * fit / height);
        _modelMatrix->Translate(2 * x + (2 * origin.X - canvas.X) * fit / width,
                                -2 * y + (canvas.Y - 2 * origin.Y) * fit / height);
    }

    bool draw(float dt, float mouth, float x, float y) {
        time += dt;
        _model->LoadParameters();
        const bool moving = _motionManager->UpdateMotion(_model, dt);
        _model->SaveParameters();
        if (!moving && _eyeBlink) _eyeBlink->UpdateParameters(_model, dt);
        _expressionManager->UpdateMotion(_model, dt);
        _dragManager->Set(x, y);
        _dragManager->Update(dt);
        _model->AddParameterValue(eyeX, _dragManager->GetX());
        _model->AddParameterValue(eyeY, _dragManager->GetY());
        _model->AddParameterValue(angleX, 20 * _dragManager->GetX());
        _model->AddParameterValue(angleY, 20 * _dragManager->GetY());
        _model->AddParameterValue(breath, 0.25f * (1 + sinf(time * 1.8f)));
        if (_physics) _physics->Evaluate(_model, dt);
        if (_pose) _pose->UpdateParameters(_model, dt);
        if (mouth >= 0) {
            for (int i = 0; i < lips.GetSize(); ++i) _model->SetParameterValue(lips[i], mouth);
        }
        _model->Update();

        glViewport(0, 0, width, height);
        glClearColor(0, 0, 0, 0);
        glClear(GL_COLOR_BUFFER_BIT);
        auto targets = CubismOffscreenManager_OpenGLES2::GetInstance();
        targets->BeginFrameProcess();
        renderer()->SetMvpMatrix(_modelMatrix);
        renderer()->DrawModel();
        targets->EndFrameProcess();
        targets->ReleaseStaleRenderTextures();
        return _motionManager->IsFinished();
    }
};

Avatar* avatar(jlong handle) { return reinterpret_cast<Avatar*>(handle); }
} // namespace

#define JNI(type, name) extern "C" JNIEXPORT type JNICALL \
    Java_com_ai_assistance_operit_features_orbit_live2d_Live2DNative_##name

JNI(jboolean, init)(JNIEnv* env, jclass, jstring directory) {
    static Allocator allocator;
    static CubismFramework::Option options{};
    const char* path = env->GetStringUTFChars(directory, nullptr);
    assets = std::string(path) + "/assets/";
    env->ReleaseStringUTFChars(directory, path);
    options.LoadFileFunction = shader;
    options.ReleaseBytesFunction = [](csmByte* data) { delete[] data; };
    if (!CubismFramework::StartUp(&allocator, &options)) return false;
    CubismFramework::Initialize();
    return CubismFramework::IsInitialized();
}

JNI(void, dispose)(JNIEnv*, jclass) {
    CubismOffscreenManager_OpenGLES2::ReleaseInstance();
    CubismFramework::Dispose();
    CubismFramework::CleanUp();
}

JNI(jlong, create)(JNIEnv* env, jclass, jbyteArray moc, jobjectArray eyes, jobjectArray lips,
                   jobjectArray hits, jfloatArray canvas) {
    auto a = std::make_unique<Avatar>();
    Bytes bytes(env, moc);
    if (!bytes.data || bytes.size < 64) return 0;
    a->LoadModel(bytes.data, bytes.size, true);
    auto model = a->GetModel();
    if (!model || !(model->GetCanvasWidth() > 0 && model->GetCanvasHeight() > 0)) return 0;
    readIds(env, eyes, a->eyes);
    readIds(env, lips, a->lips);
    readIds(env, hits, a->hits);
    a->effects();
    const float size[] = {model->GetCanvasWidthPixel(), model->GetCanvasHeightPixel()};
    env->SetFloatArrayRegion(canvas, 0, 2, size);
    return reinterpret_cast<jlong>(a.release());
}

JNI(jboolean, physics)(JNIEnv* env, jclass, jlong h, jbyteArray data, jobjectArray names) {
    auto a = avatar(h);
    csmVector<CubismIdHandle> ids;
    readIds(env, names, ids);
    for (int i = 0; i < ids.GetSize(); ++i) {
        if (a->GetModel()->GetParameterIndex(ids[i]) >= a->GetModel()->GetParameterCount()) return false;
    }
    Bytes bytes(env, data);
    a->LoadPhysics(bytes.data, bytes.size);
    return a->hasPhysics();
}

JNI(jboolean, pose)(JNIEnv* env, jclass, jlong h, jbyteArray data) {
    Bytes bytes(env, data);
    avatar(h)->LoadPose(bytes.data, bytes.size);
    return avatar(h)->hasPose();
}

JNI(void, release)(JNIEnv*, jclass, jlong h) { delete avatar(h); }

JNI(void, renderer)(JNIEnv* env, jclass, jlong h, jint width, jint height, jintArray textures) {
    auto a = avatar(h);
    a->CreateRenderer(width, height);
    a->renderer()->IsPremultipliedAlpha(true);
    const auto count = env->GetArrayLength(textures);
    auto ids = env->GetIntArrayElements(textures, nullptr);
    for (int i = 0; i < count; ++i) a->renderer()->BindTexture(i, ids[i]);
    env->ReleaseIntArrayElements(textures, ids, JNI_ABORT);
}

JNI(void, resize)(JNIEnv*, jclass, jlong h, jint width, jint height, jfloat scale, jfloat x, jfloat y) {
    auto a = avatar(h);
    if (width != a->width || height != a->height) a->SetRenderTargetSize(width, height);
    a->width = width;
    a->height = height;
    a->transform(scale, x, y);
}

JNI(jboolean, draw)(JNIEnv*, jclass, jlong h, jfloat dt, jfloat mouth, jfloat x, jfloat y) {
    return avatar(h)->draw(dt, mouth, x, y);
}

JNI(jboolean, motion)(JNIEnv* env, jclass, jlong h, jbyteArray data, jfloat fadeIn, jfloat fadeOut) {
    return avatar(h)->play(Bytes(env, data), fadeIn, fadeOut);
}

JNI(void, expression)(JNIEnv* env, jclass, jlong h, jbyteArray data) {
    if (!data) return avatar(h)->expression(nullptr);
    Bytes bytes(env, data);
    avatar(h)->expression(&bytes);
}

JNI(jint, hit)(JNIEnv*, jclass, jlong h, jfloat x, jfloat y) {
    auto a = avatar(h);
    for (int i = 0; i < a->hits.GetSize(); ++i) {
        auto index = a->GetModel()->GetDrawableIndex(a->hits[i]);
        if (index >= 0 && a->GetModel()->GetDrawableVertexCount(index) > 0 &&
            a->IsHit(a->hits[i], 2 * x / a->width - 1, 1 - 2 * y / a->height)) return i;
    }
    return -1;
}
