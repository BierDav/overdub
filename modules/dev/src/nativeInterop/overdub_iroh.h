/* What src/appleMain/swift/Shim.swift offers. The library of iroh for Apple is written in Swift. */

/* Everything that comes back is only there during the call, but `object` until it is released. */
typedef void (*overdub_iroh_done)(void* context, void* object, const unsigned char* bytes, long size, const char* error);

void overdub_iroh_bind(void* context, overdub_iroh_done done);
void overdub_iroh_connect(void* endpoint, const char* key, const char* address, const char* protocol, void* context, overdub_iroh_done done);
void overdub_iroh_ask(void* connection, const unsigned char* question, long size, void* context, overdub_iroh_done done);
void overdub_iroh_read(void* stream, void* context, overdub_iroh_done done);
void overdub_iroh_close_connection(void* connection);
void overdub_iroh_close_endpoint(void* endpoint);
void overdub_iroh_release(void* object);
