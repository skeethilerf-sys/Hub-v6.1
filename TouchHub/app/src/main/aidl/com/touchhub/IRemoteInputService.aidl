package com.touchhub;

interface IRemoteInputService {
    void tap(float x, float y);
    void press(int key, float x, float y);
    void move(int key, float x, float y);
    void release(int key);
    void releaseAll();
    void destroy();
}
