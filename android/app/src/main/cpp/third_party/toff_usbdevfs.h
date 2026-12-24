#ifndef TOFF_USBDEVFS_H
#define TOFF_USBDEVFS_H

/*
 * Compat usbdevfs: usa <linux/usbdevice_fs.h> del sistema/NDK si existe; si
 * no (algunos NDK no lo incluyen), define las estructuras e ioctls mínimos
 * compatibles con el kernel UAPI (mismo layout y mismos números _IOC, así el
 * ioctl funciona igual). Solo se usan los subconjuntos que necesita TOFF.
 */
#include <sys/ioctl.h>
#include <stdint.h>

#if defined(__has_include)
#if __has_include(<linux/usbdevice_fs.h>)
#include <linux/usbdevice_fs.h>
#define TOFF_USBDEVFS_BUNDLED 0
#endif
#endif

#ifndef TOFF_USBDEVFS_BUNDLED

/* --- Definiciones mínimas (idénticas al kernel UAPI en layout y tamaño) --- */

struct usbdevfs_iso_packet_desc {
    unsigned int length;
    unsigned int actual_length;
    unsigned int status;
};

struct usbdevfs_urb {
    unsigned char type;
    unsigned char endpoint;
    int status;
    unsigned int flags;
    void *buffer;
    int buffer_length;
    int actual_length;
    int start_frame;
    union {
        int number_of_packets;
        unsigned int stream_id;
    };
    int error_count;
    unsigned int signr;
    void *usercontext; /* ¡¡NO omitir!! El kernel lo incluye; cambia sizeof y
                          por tanto el número de ioctl USBDEVFS_SUBMITURB. */
    struct usbdevfs_iso_packet_desc iso_frame_desc[0];
};

struct usbdevfs_ctrltransfer {
    uint8_t bRequestType;
    uint8_t bRequest;
    uint16_t wValue;
    uint16_t wIndex;
    uint16_t wLength;
    uint32_t timeout;
    void *data;
};

struct usbdevfs_setinterface {
    unsigned int interface;
    unsigned int altsetting;
};

struct usbdevfs_ioctl {
    int ifno;
    int ioctl_code;
    void *data;
};

#define USBDEVFS_CONTROL _IOWR('U', 0, struct usbdevfs_ctrltransfer)
#define USBDEVFS_SETINTERFACE _IOR('U', 4, struct usbdevfs_setinterface)
#define USBDEVFS_SUBMITURB _IOR('U', 10, struct usbdevfs_urb)
#define USBDEVFS_DISCARDURB _IO('U', 11)
#define USBDEVFS_REAPURBNDELAY _IOW('U', 13, void *)
#define USBDEVFS_CLAIMINTERFACE _IOR('U', 15, unsigned int)
#define USBDEVFS_RELEASEINTERFACE _IOR('U', 16, unsigned int)
#define USBDEVFS_IOCTL _IOWR('U', 18, struct usbdevfs_ioctl)
#define USBDEVFS_DISCONNECT _IO('U', 22)
#define USBDEVFS_CONNECT _IO('U', 23)

#define USBDEVFS_URB_TYPE_ISO 0
#define USBDEVFS_URB_ISO_ASAP 0x02
#define USBDEVFS_URB_SHORT_NOT_OK 0x01

#endif /* !TOFF_USBDEVFS_BUNDLED */

/*
 * Red de seguridad: el número de ioctl USBDEVFS_SUBMITURB codifica
 * sizeof(struct usbdevfs_urb). Si el layout no coincide con el UAPI del kernel
 * del dispositivo (56 bytes en 64-bit por el campo usercontext; 44 en 32-bit),
 * el ioctl fallaría con EINVAL. Lo mismo aplica a struct usbdevfs_ioctl
 * (16 bytes en 64-bit; 12 en 32-bit). Estos static_assert lo detectan al compilar.
 */
#if defined(__cplusplus) && (__cplusplus >= 201103L)
#if __SIZEOF_POINTER__ == 8
static_assert(sizeof(struct usbdevfs_urb) == 56,
              "usbdevfs_urb debe medir 56 bytes en 64-bit (UAPI kernel con usercontext)");
static_assert(sizeof(struct usbdevfs_ioctl) == 16,
              "usbdevfs_ioctl debe medir 16 bytes en 64-bit (UAPI kernel)");
#else
static_assert(sizeof(struct usbdevfs_urb) == 44,
              "usbdevfs_urb debe medir 44 bytes en 32-bit (UAPI kernel con usercontext)");
static_assert(sizeof(struct usbdevfs_ioctl) == 12,
              "usbdevfs_ioctl debe medir 12 bytes en 32-bit (UAPI kernel)");
#endif
#endif /* __cplusplus */

#endif /* TOFF_USBDEVFS_H */
