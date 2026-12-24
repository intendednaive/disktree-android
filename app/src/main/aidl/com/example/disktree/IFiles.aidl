package com.example.disktree;
interface IFiles {
    ParcelFileDescriptor list(String path) = 1;
    boolean delete(String path) = 2;
    void destroy() = 16777114;
}
