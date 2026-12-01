// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once

#include <jni.h>

class JniAttachGuard {
public:
    explicit JniAttachGuard(JavaVM *jvm) : jvm_(jvm) {
        if (!jvm_) return;
        const jint rc = jvm_->GetEnv(reinterpret_cast<void **>(&env_), JNI_VERSION_1_6);
        if (rc == JNI_EDETACHED) {
            if (jvm_->AttachCurrentThread(&env_, nullptr) == JNI_OK) {
                attached_ = true;
            } else {
                env_ = nullptr;
            }
        } else if (rc != JNI_OK) {
            env_ = nullptr;
        }
    }

    ~JniAttachGuard() {
        if (attached_ && jvm_) {
            jvm_->DetachCurrentThread();
        }
    }

    JniAttachGuard(const JniAttachGuard &) = delete;
    JniAttachGuard &operator=(const JniAttachGuard &) = delete;

    JNIEnv *env() const { return env_; }
    explicit operator bool() const { return env_ != nullptr; }

private:
    JavaVM *jvm_{nullptr};
    JNIEnv *env_{nullptr};
    bool attached_{false};
};
