//! EGL and OpenGL ES for native libraries: ANGLE's, in libangle.so beside this library (framework/angle.py).
//!
//! GL's functions pass their arguments to macOS's code as they are, except for the ones below: from the ninth argument on they
//! are on the stack, where Android gives each 8 bytes and macOS as many as it is large. Each of these has a function in between
//! that takes all of them as 8 bytes, which is what Android's caller does, and passes them on as macOS does.
use std::ffi::{c_char, CStr};
use std::sync::atomic::{AtomicUsize, Ordering};

/// A function with 8 arguments in registers and these on the stack.
macro_rules! between {
    ($($name:ident($($more:ident: $type:ty),+);)*) => {
        #[allow(non_snake_case, non_upper_case_globals)]
        mod between {
            use super::*;
            $(
                pub static $name: AtomicUsize = AtomicUsize::new(0);
                pub mod $name {
                    use super::*;
                    pub unsafe extern "C" fn call(a: u64, b: u64, c: u64, d: u64, e: u64, f: u64, g: u64, h: u64, $($more: u64),+) -> u64 {
                        let real: unsafe extern "C" fn(u64, u64, u64, u64, u64, u64, u64, u64, $($type),+) -> u64 =
                            std::mem::transmute(super::$name.load(Ordering::Relaxed));
                        real(a, b, c, d, e, f, g, h, $($more as $type),+)
                    }
                }
            )*
        }

        /// What a guest is to call for the function `name` at `address`.
        fn adapt(name: &[u8], address: usize) -> usize {
            $(
                if name == stringify!($name).as_bytes() {
                    between::$name.store(address, Ordering::Relaxed);
                    return between::$name::call as *const () as usize;
                }
            )*
            address
        }
    };
}

between! {
    glBlitFramebuffer(i: u32, j: u32);
    glBlitFramebufferANGLE(i: u32, j: u32);
    glBlitFramebufferNV(i: u32, j: u32);
    glClearTexSubImageEXT(i: u32, j: u32, k: u64);
    glCompressedTexSubImage3D(i: u32, j: u32, k: u64);
    glCompressedTexSubImage3DOES(i: u32, j: u32, k: u64);
    glCopyImageSubData(i: u32, j: u32, k: u32, l: u32, m: u32, n: u32, o: u32);
    glCopyImageSubDataEXT(i: u32, j: u32, k: u32, l: u32, m: u32, n: u32, o: u32);
    glCopyImageSubDataOES(i: u32, j: u32, k: u32, l: u32, m: u32, n: u32, o: u32);
    glCopySubTexture3DANGLE(i: u32, j: u32, k: u32, l: u32, m: u32, n: u32, o: u8, p: u8, q: u8);
    glCopySubTextureCHROMIUM(i: u32, j: u32, k: u32, l: u8, m: u8, n: u8);
    glCopyTexture3DANGLE(i: u8, j: u8);
    glCopyTextureCHROMIUM(i: u8, j: u8);
    glTexImage3DRobustANGLE(i: u32, j: u32, k: u64);
    glTexStorageMemFlags2DMultisampleANGLE(i: u32, j: u32, k: u64);
    glTexStorageMemFlags3DANGLE(i: u32, j: u32, k: u64);
    glTexStorageMemFlags3DMultisampleANGLE(i: u64, j: u32, k: u32, l: u64);
    glTexSubImage3D(i: u32, j: u32, k: u64);
    glTexSubImage3DOES(i: u32, j: u32, k: u64);
    glTexSubImage3DRobustANGLE(i: u32, j: u32, k: u32, l: u64);
}

/// ANGLE's `eglGetProcAddress`, for `ask` to call.
static FIND: AtomicUsize = AtomicUsize::new(0);

unsafe extern "C" fn ask(name: *const c_char) -> usize {
    let find: unsafe extern "C" fn(*const c_char) -> usize = std::mem::transmute(FIND.load(Ordering::Relaxed));
    match find(name) {
        0 => 0,
        address => adapt(CStr::from_ptr(name).to_bytes(), address),
    }
}

/// Whether libangle.so is what stands for this library of Android's.
pub fn is(library: &str) -> bool {
    matches!(library, "libEGL.so" | "libGLESv1_CM.so" | "libGLESv2.so" | "libGLESv3.so")
}

/// The guest's function for a name that ANGLE has at `address`.
pub fn guest(name: &CStr, address: usize) -> usize {
    if name == c"eglGetProcAddress" {
        FIND.store(address, Ordering::Relaxed);
        return ask as *const () as usize;
    }
    adapt(name.to_bytes(), address)
}
