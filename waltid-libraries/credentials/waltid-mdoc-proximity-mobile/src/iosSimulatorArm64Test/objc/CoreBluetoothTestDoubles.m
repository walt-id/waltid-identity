#import "CoreBluetoothTestDoubles.h"
#import <objc/runtime.h>

@interface WIDFakeCentral : NSObject
@property(nonatomic, weak) id<CBCentralManagerDelegate> fakeDelegate;
@property(nonatomic) NSUInteger disconnects;
@end
@implementation WIDFakeCentral
- (id<CBCentralManagerDelegate>)delegate { return self.fakeDelegate; }
- (void)setDelegate:(id<CBCentralManagerDelegate>)delegate { self.fakeDelegate = delegate; }
- (CBManagerState)state { return CBManagerStatePoweredOn; }
- (void)scanForPeripheralsWithServices:(NSArray<CBUUID *> *)services options:(NSDictionary *)options {}
- (void)stopScan {}
- (void)connectPeripheral:(CBPeripheral *)peripheral options:(NSDictionary *)options {}
- (void)cancelPeripheralConnection:(CBPeripheral *)peripheral { self.disconnects++; }
@end

@interface WIDFakePeripheral : NSObject
@property(nonatomic, weak) id<CBPeripheralDelegate> fakeDelegate;
@property(nonatomic, strong) NSArray<CBService *> *fakeServices;
@property(nonatomic, strong) NSMutableArray<NSData *> *writes;
@property(nonatomic) BOOL writable;
@property(nonatomic) BOOL backpressure;
@end
@implementation WIDFakePeripheral
- (id<CBPeripheralDelegate>)delegate { return self.fakeDelegate; }
- (void)setDelegate:(id<CBPeripheralDelegate>)delegate { self.fakeDelegate = delegate; }
- (NSArray<CBService *> *)services { return self.fakeServices; }
- (BOOL)canSendWriteWithoutResponse { return self.writable; }
- (NSUInteger)maximumWriteValueLengthForType:(CBCharacteristicWriteType)type { return 64; }
- (void)discoverServices:(NSArray<CBUUID *> *)services {}
- (void)discoverCharacteristics:(NSArray<CBUUID *> *)characteristics forService:(CBService *)service {}
- (void)readValueForCharacteristic:(CBCharacteristic *)characteristic {}
- (void)setNotifyValue:(BOOL)enabled forCharacteristic:(CBCharacteristic *)characteristic {}
- (void)writeValue:(NSData *)data forCharacteristic:(CBCharacteristic *)characteristic type:(CBCharacteristicWriteType)type {
    [self.writes addObject:[data copy]];
    if (self.backpressure) self.writable = NO;
}
@end

@interface WIDFakeCharacteristic : CBMutableCharacteristic
@property(nonatomic) BOOL fakeNotifying;
@end
@implementation WIDFakeCharacteristic
- (BOOL)isNotifying { return self.fakeNotifying; }
@end

CBCentralManager *WIDTestCentral(id<CBCentralManagerDelegate> delegate) {
    // Objective-C selector doubles keep OS init/dealloc and radio services outside these tests.
    WIDFakeCentral *central = [WIDFakeCentral new];
    central.fakeDelegate = delegate;
    return (CBCentralManager *)central;
}
CBPeripheral *WIDTestPeripheral(void) {
    WIDFakePeripheral *peer = [WIDFakePeripheral new];
    peer.writes = [NSMutableArray new];
    peer.writable = YES;
    return (CBPeripheral *)peer;
}
void WIDTestSetServices(CBPeripheral *peer, NSArray<CBService *> *services) { ((WIDFakePeripheral *)peer).fakeServices = services; }
void WIDTestSetWritable(CBPeripheral *peer, BOOL writable) { ((WIDFakePeripheral *)peer).writable = writable; }
void WIDTestSetBackpressure(CBPeripheral *peer, BOOL backpressure) { ((WIDFakePeripheral *)peer).backpressure = backpressure; }
NSArray<NSData *> *WIDTestWrites(CBPeripheral *peer) { return ((WIDFakePeripheral *)peer).writes; }
NSUInteger WIDTestDisconnects(CBCentralManager *central) { return ((WIDFakeCentral *)central).disconnects; }
CBMutableCharacteristic *WIDTestCharacteristic(CBUUID *uuid, BOOL notifying) {
    WIDFakeCharacteristic *characteristic = [[WIDFakeCharacteristic alloc] initWithType:uuid
        properties:CBCharacteristicPropertyNotify | CBCharacteristicPropertyWriteWithoutResponse
        value:nil permissions:CBAttributePermissionsReadable | CBAttributePermissionsWriteable];
    characteristic.fakeNotifying = notifying;
    return characteristic;
}

@interface WIDFakePeripheralManager : NSObject
@property(nonatomic, weak) id<CBPeripheralManagerDelegate> fakeDelegate;
@property(nonatomic, strong) CBMutableService *fakeService;
@property(nonatomic, strong) NSMutableArray<NSData *> *notifications;
@property(nonatomic) BOOL writable;
@property(nonatomic) NSUInteger responseCount;
@property(nonatomic) NSUInteger removeServicesCount;
@property(nonatomic) NSUInteger unpublishCount;
@end
@implementation WIDFakePeripheralManager
- (id<CBPeripheralManagerDelegate>)delegate { return self.fakeDelegate; }
- (void)setDelegate:(id<CBPeripheralManagerDelegate>)delegate { self.fakeDelegate = delegate; }
- (CBManagerState)state { return CBManagerStatePoweredOn; }
- (void)addService:(CBMutableService *)service {
    self.fakeService = service;
    [self.fakeDelegate peripheralManager:(CBPeripheralManager *)self didAddService:service error:nil];
}
- (void)startAdvertising:(NSDictionary *)data { [self.fakeDelegate peripheralManagerDidStartAdvertising:(CBPeripheralManager *)self error:nil]; }
- (void)stopAdvertising {}
- (void)publishL2CAPChannelWithEncryption:(BOOL)encrypted {
    [self.fakeDelegate peripheralManager:(CBPeripheralManager *)self didPublishL2CAPChannel:0x85 error:nil];
}
- (void)unpublishL2CAPChannel:(CBL2CAPPSM)PSM { self.unpublishCount++; }
- (void)removeAllServices { self.removeServicesCount++; }
- (void)respondToRequest:(CBATTRequest *)request withResult:(CBATTError)result { self.responseCount++; }
- (BOOL)updateValue:(NSData *)value forCharacteristic:(CBMutableCharacteristic *)characteristic onSubscribedCentrals:(NSArray<CBCentral *> *)centrals {
    if (!self.writable) return NO;
    [self.notifications addObject:[value copy]];
    return YES;
}
@end

@interface WIDFakeReaderCentral : NSObject
@property(nonatomic, strong) NSUUID *fakeIdentifier;
@end
@implementation WIDFakeReaderCentral
- (NSUUID *)identifier { return self.fakeIdentifier; }
- (NSUInteger)maximumUpdateValueLength { return 64; }
@end

@interface WIDTestStreamChannel : NSObject
@property(nonatomic, strong) CBCentral *peer;
@property(nonatomic, strong) NSInputStream *inputStream;
@property(nonatomic, strong) NSOutputStream *outputStream;
@end
@implementation WIDTestStreamChannel
- (CBL2CAPPSM)PSM { return 0x85; }
@end

CBL2CAPChannel *WIDTestChannel(CBCentral *peer, NSData *data) {
    WIDTestStreamChannel *channel = [WIDTestStreamChannel new];
    channel.peer = peer;
    channel.inputStream = [NSInputStream inputStreamWithData:data];
    channel.outputStream = [NSOutputStream outputStreamToMemory];
    return (CBL2CAPChannel *)channel;
}

@interface WIDFakeRequest : CBATTRequest
@property(nonatomic, strong) CBCentral *fakeCentral;
@property(nonatomic, strong) CBCharacteristic *fakeCharacteristic;
@property(nonatomic, strong) NSData *fakeValue;
@end
@implementation WIDFakeRequest
- (CBCentral *)central { return self.fakeCentral; }
- (CBCharacteristic *)characteristic { return self.fakeCharacteristic; }
- (NSData *)value { return self.fakeValue; }
- (void)setValue:(NSData *)value { self.fakeValue = value; }
- (NSUInteger)offset { return 0; }
@end

CBPeripheralManager *WIDTestPeripheralManager(id<CBPeripheralManagerDelegate> delegate) {
    WIDFakePeripheralManager *manager = [WIDFakePeripheralManager new];
    manager.fakeDelegate = delegate;
    manager.notifications = [NSMutableArray new];
    manager.writable = YES;
    return (CBPeripheralManager *)manager;
}
CBCentral *WIDTestReaderCentral(void) {
    WIDFakeReaderCentral *central = [WIDFakeReaderCentral new];
    central.fakeIdentifier = [NSUUID UUID];
    return (CBCentral *)central;
}
CBATTRequest *WIDTestWriteRequest(CBCentral *central, CBCharacteristic *characteristic, NSData *value) {
    WIDFakeRequest *request = class_createInstance(WIDFakeRequest.class, 0);
    request.fakeCentral = central;
    request.fakeCharacteristic = characteristic;
    request.fakeValue = value;
    return (CBATTRequest *)request;
}
void WIDTestSetUpdateReady(CBPeripheralManager *manager, BOOL writable) { ((WIDFakePeripheralManager *)manager).writable = writable; }
NSArray<NSData *> *WIDTestNotifications(CBPeripheralManager *manager) { return ((WIDFakePeripheralManager *)manager).notifications; }
NSUInteger WIDTestResponseCount(CBPeripheralManager *manager) { return ((WIDFakePeripheralManager *)manager).responseCount; }
NSUInteger WIDTestRemoveServicesCount(CBPeripheralManager *manager) { return ((WIDFakePeripheralManager *)manager).removeServicesCount; }
NSUInteger WIDTestUnpublishCount(CBPeripheralManager *manager) { return ((WIDFakePeripheralManager *)manager).unpublishCount; }
CBCharacteristic *WIDTestInput(CBPeripheralManager *manager) { return ((WIDFakePeripheralManager *)manager).fakeService.characteristics[1]; }
CBMutableService *WIDTestPublishedService(CBPeripheralManager *manager) { return ((WIDFakePeripheralManager *)manager).fakeService; }
