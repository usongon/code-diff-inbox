// Only built inside a throw-away test root. No event injection into other applications.
#import <Cocoa/Cocoa.h>
#import <stdio.h>
#import <unistd.h>

int main(void) {
    @autoreleasepool {
        NSApplication *app = NSApplication.sharedApplication;
        [app setActivationPolicy:NSApplicationActivationPolicyRegular];
        NSWindow *window = [[NSWindow alloc] initWithContentRect:NSMakeRect(0, 0, 340, 64)
            styleMask:NSWindowStyleMaskTitled backing:NSBackingStoreBuffered defer:NO];
        window.title = @"Code Diff Inbox · 切换应用测试";
        [window center];
        NSRunningApplication *parent = [NSRunningApplication runningApplicationWithProcessIdentifier:getppid()];
        // A notification can arrive before the first command or after focus has already changed.
        // Reply once per command only when the target state is observable on AppKit's main thread.
        __block char pending = 0;
        void (^acknowledge)(void) = ^{
            if (pending == 'f' && app.isActive && window.isKeyWindow) {
                puts("active");
            } else if (pending == 'b' && !app.isActive) {
                puts("inactive");
            } else {
                return;
            }
            pending = 0;
            fflush(stdout);
        };
        NSNotificationCenter *center = NSNotificationCenter.defaultCenter;
        [center addObserverForName:NSApplicationDidFinishLaunchingNotification object:app queue:nil
                        usingBlock:^(NSNotification *note) {
            puts("ready");
            fflush(stdout);
        }];
        for (NSNotificationName name in @[NSApplicationDidBecomeActiveNotification,
                                          NSApplicationDidResignActiveNotification,
                                          NSWindowDidBecomeKeyNotification]) {
            [center addObserverForName:name object:nil queue:nil usingBlock:^(NSNotification *note) {
                acknowledge();
            }];
        }
        dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
            char command[32];
            while (fgets(command, sizeof command, stdin)) {
                BOOL back = command[0] == 'b';
                dispatch_async(dispatch_get_main_queue(), ^{
                    pending = back ? 'b' : 'f';
                    if (back) {
                        if (@available(macOS 14.0, *)) [app yieldActivationToApplication:parent];
                        [parent activateWithOptions:0];
                    } else {
                        [window makeKeyAndOrderFront:nil];
                        [app activateIgnoringOtherApps:YES];
                    }
                    acknowledge();
                });
            }
            dispatch_async(dispatch_get_main_queue(), ^{ [app terminate:nil]; });
        });
        [app run];
    }
    return 0;
}
